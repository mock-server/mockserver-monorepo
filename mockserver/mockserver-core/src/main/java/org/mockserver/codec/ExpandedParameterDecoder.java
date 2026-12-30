package org.mockserver.codec;

import io.netty.handler.codec.http.HttpConstants;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.BodySource;
import org.mockserver.matchers.MatchingTimeoutExecutor;
import org.mockserver.model.Cookies;
import org.mockserver.model.Header;
import org.mockserver.model.Headers;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.model.NottableString;
import org.mockserver.model.Parameter;
import org.mockserver.model.ParameterStyle;
import org.mockserver.model.Parameters;
import org.mockserver.openapi.OpenApiSchemaTypes;
import org.mockserver.url.PercentDecoding;
import org.slf4j.event.Level;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.model.NottableOptionalString.optional;
import static org.mockserver.model.NottableString.string;

public class ExpandedParameterDecoder {

    /**
     * The most parameters a url-encoded form body is decoded into; each value of a repeated name counts.
     */
    public static final int MAX_FORM_PARAMETERS = 1000;

    private static final Pattern QUOTED_PARAMETER_VALUE = Pattern.compile("\\s*^[\"']+(.*)[\"']+\\s*$");
    private static final Pattern JSON_VALUE = Pattern.compile("(?s)^\\s*[{\\[].*[}\\]]\\s*$");

    private final Configuration configuration;
    private final MockServerLogger mockServerLogger;

    public ExpandedParameterDecoder(Configuration configuration, MockServerLogger mockServerLogger) {
        this.configuration = configuration;
        this.mockServerLogger = mockServerLogger;
    }

    /**
     * @return the decoded form parameters, or {@code null} when the body has more than {@link #MAX_FORM_PARAMETERS}
     * parameters (logged), which a form parameter matcher treats as not matching
     */
    public Parameters retrieveFormParameters(String parameterString, boolean hasPath) {
        return retrieveFormParameters(parameterString, hasPath, null);
    }

    /**
     * As {@link #retrieveFormParameters(String, boolean)}, logging the warning for a body over the limit once per
     * request when {@code source} is the request it came from.
     */
    public Parameters retrieveFormParameters(String parameterString, boolean hasPath, BodySource source) {
        Parameters parameters = new Parameters();
        Map<String, List<String>> parameterMap = Collections.emptyMap();
        if (isNotBlank(parameterString)) {
            try {
                hasPath = parameterString.startsWith("/") || parameterString.contains("?") || hasPath;
                // the decoder stops at its limit, so one past the limit tells "too many" from "exactly the limit"
                parameterMap = new QueryStringDecoder(parameterString, HttpConstants.DEFAULT_CHARSET, hasPath, MAX_FORM_PARAMETERS + 1, !configuration.useSemicolonAsQueryParameterSeparator()).parameters();
            } catch (IllegalArgumentException iae) {
                logUndecodable(parameterString, hasPath, iae);
            }
            // each parameter takes at least one character and a separator, so a shorter body is within the limit
            if (parameterString.length() > 2 * MAX_FORM_PARAMETERS && valueCount(parameterMap) > MAX_FORM_PARAMETERS) {
                warnTooManyFormParameters(source);
                return null;
            }
        }
        return parameters.withEntries(parameterMap);
    }

    private static int valueCount(Map<String, List<String>> parameterMap) {
        int count = 0;
        for (List<String> values : parameterMap.values()) {
            count += values.size();
        }
        return count;
    }

    /**
     * Logs that a form body has more than {@link #MAX_FORM_PARAMETERS} parameters, once per request when
     * {@code source} is the request it came from.
     */
    public void warnTooManyFormParameters(BodySource source) {
        if (source != null) {
            source.warnOnce(() -> logTooManyFormParameters(source.requestForLogging()));
        } else {
            logTooManyFormParameters(null);
        }
    }

    private void logTooManyFormParameters(HttpRequest request) {
        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.WARN)
                    .setCorrelationId(request != null ? request.getLogCorrelationId() : null)
                    .setMessageFormat("form body has more than " + MAX_FORM_PARAMETERS + " parameter values, so it is treated as not matching form parameter and JSON Schema body matchers")
            );
        }
    }

    public Parameters retrieveQueryParameters(String parameterString, boolean hasPath) {
        if (isNotBlank(parameterString)) {
            Map<String, List<String>> parameterMap = decodeQuery(parameterString, hasPath);
            return new Parameters().withEntries(parameterMap != null ? parameterMap : Collections.emptyMap()).withRawParameterString(rawQuery(parameterString));
        }
        return null;
    }

    private static String rawQuery(String parameterString) {
        return parameterString.contains("?") ? StringUtils.substringAfter(parameterString, "?") : parameterString;
    }

    // null when the query cannot be decoded (logged)
    private Map<String, List<String>> decodeQuery(String parameterString, boolean hasPath) {
        try {
            hasPath = parameterString.startsWith("/") || parameterString.contains("?") || hasPath;
            return new QueryStringDecoder(parameterString, HttpConstants.DEFAULT_CHARSET, parameterString.contains("/") || hasPath, Integer.MAX_VALUE, true).parameters();
        } catch (IllegalArgumentException iae) {
            logUndecodable(parameterString, hasPath, iae);
            return null;
        }
    }

    /**
     * The request carries the parameters split without decoding (decoding is what failed), so when
     * redactSecretsInLog is on the credential values of sensitive parameters are masked in the logged string and in
     * the decoder's message, which quote them raw.
     */
    private void logUndecodable(String parameterString, boolean hasPath, IllegalArgumentException iae) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setHttpRequest(org.mockserver.model.HttpRequest.request(hasPath || parameterString.contains("?") ? StringUtils.substringBefore(parameterString, "?") : "")
                    .withQueryStringParameters(undecodedParameters(parameterString, hasPath)))
                .setMessageFormat("exception{}while parsing query string{}")
                .setArguments(parameterString, iae.getMessage())
                .setThrowable(iae)
        );
    }

    /**
     * Sets the request's query string parameters from {@code parameterString}. When the query cannot be decoded
     * the request has no parameters, as before, and also records the raw query, so the control plane can tell
     * "undecodable" from "none".
     */
    public void applyQueryParameters(org.mockserver.model.HttpRequest httpRequest, String parameterString, boolean hasPath) {
        if (isNotBlank(parameterString)) {
            Map<String, List<String>> parameterMap = decodeQuery(parameterString, hasPath);
            String rawQuery = rawQuery(parameterString);
            httpRequest.withQueryStringParameters(new Parameters().withEntries(parameterMap != null ? parameterMap : Collections.emptyMap()).withRawParameterString(rawQuery));
            if (parameterMap == null) {
                httpRequest.withUndecodableQueryString(rawQuery);
            }
        } else {
            httpRequest.withQueryStringParameters((Parameters) null);
        }
    }

    public static Parameters undecodedParameters(String parameterString, boolean hasPath) {
        String query = parameterString.contains("?") ? StringUtils.substringAfter(parameterString, "?") : (hasPath || parameterString.startsWith("/") ? "" : parameterString);
        Parameters parameters = new Parameters();
        for (String pair : query.split("[&;]")) {
            if (!pair.isEmpty()) {
                int equals = pair.indexOf('=');
                parameters.withEntry(equals < 0 ? pair : pair.substring(0, equals), equals < 0 ? "" : pair.substring(equals + 1));
            }
        }
        return parameters;
    }

    /**
     * The expectation's parameter name, as a regex, against a request parameter name, bounded by the
     * shared regex matching timeout. An invalid regex throws {@link java.util.regex.PatternSyntaxException},
     * as {@link String#matches(String)} did.
     */
    private boolean parameterNameMatches(String matcherName, String matchedName) {
        return MatchingTimeoutExecutor.matchesWithRegexTimeout(MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration), mockServerLogger, "parameter name", Pattern.compile(matcherName), matchedName, true);
    }

    public void splitParameters(Parameters matcher, Parameters matched) {
        splitParameters(matcher, matched, false, false, Integer.MAX_VALUE);
    }

    /**
     * As {@link #splitParameters(Parameters, Parameters)} for path parameters: each item, key and value of a parameter
     * whose matcher name has the {@code array} or {@code object} schema type an OpenAPI expectation gives it is also
     * percent-decoded once it is split off, so an escaped separator such as {@code %2C} stays inside it.
     */
    public void splitPathParameters(Parameters matcher, Parameters matched) {
        splitParameters(matcher, matched, true, false, Integer.MAX_VALUE);
    }

    /**
     * As {@link #splitPathParameters} but only for the parameters it percent-decodes, so a control-plane match, such as a
     * verification with an OpenAPI definition, reads a recorded request's path the way the data-plane match did.
     */
    public void splitPercentDecodedPathParameters(Parameters matcher, Parameters matched) {
        if (matcher != null && matcher.anyKey(PathParametersDecoder::isPercentDecodedAfterSplitting)) {
            splitParameters(matcher, matched, true, true, Integer.MAX_VALUE);
        }
    }

    /**
     * As {@link #splitParameters(Parameters, Parameters)} for the parameters of a form body: they may be split into
     * at most {@link #MAX_FORM_PARAMETERS} values in all.
     *
     * @return false, having logged it, when splitting would give more values than that; {@code matched} is then
     * partly split and must not be matched
     */
    public boolean splitFormParameters(Parameters matcher, Parameters matched, BodySource source) {
        if (!splitParameters(matcher, matched, false, false, MAX_FORM_PARAMETERS)) {
            warnTooManyFormParameters(source);
            return false;
        }
        return true;
    }

    private boolean splitParameters(Parameters matcher, Parameters matched, boolean percentDecodePath, boolean onlyPercentDecoded, int maxValues) {
        if (matcher != null && matched != null) {
            // counted only under a bound, so the unbounded query and path split does none of the bound's work
            int valueCount = maxValues == Integer.MAX_VALUE ? 0 : matched.valueCount();
            for (Parameter matcherEntry : matcher.getEntries()) {
                ParameterStyle style = matcherEntry.getName().getParameterStyle();
                String schemaType = matcherEntry.getName().getSchemaType();
                boolean decode = percentDecodePath && PathParametersDecoder.isPercentDecodedAfterSplitting(matcherEntry.getName());
                if (onlyPercentDecoded && !decode) {
                    continue;
                }
                if (style != null && style == ParameterStyle.DEEP_OBJECT && "object".equals(schemaType)) {
                    reconstructDeepObjectParameter(matcherEntry, matched);
                } else if (style != null && style.isExploded()) {
                    for (Parameter matchedEntry : matched.getEntries()) {
                        if (matcherEntry.getName().getValue().equals(matchedEntry.getName().getValue()) || parameterNameMatches(matcherEntry.getName().getValue(), matchedEntry.getName().getValue())) {
                            if ("object".equals(schemaType) && isJsonObject(matchedEntry.getValues())) {
                                // rebuilt by an earlier match of the same request
                                continue;
                            }
                            int otherValues = valueCount - matchedEntry.getValues().size();
                            List<NottableString> splitValues = splitOnDelimiter(style, matcherEntry.getName().getValue(), matchedEntry.getValues(), remaining(maxValues, otherValues));
                            if (splitValues == null) {
                                return false;
                            }
                            if ("object".equals(schemaType)) {
                                String json;
                                NottableSchemaString schema = schema(matcherEntry.getValues());
                                if (style.isExplodedObjectStyle()) {
                                    json = reconstructExplodedObject(splitValues, decode, schema);
                                } else {
                                    json = reconstructObjectFromAlternatingValues(decode ? percentDecode(splitValues) : splitValues, schema);
                                }
                                if (json != null) {
                                    matchedEntry.replaceValues(Collections.singletonList(string(json)));
                                } else {
                                    matchedEntry.replaceValues(decode ? percentDecode(splitValues) : splitValues);
                                }
                            } else {
                                matchedEntry.replaceValues(decode ? percentDecode(splitValues) : splitValues);
                            }
                            valueCount = otherValues + matchedEntry.getValues().size();
                            matched.replaceEntry(matchedEntry);
                        }
                    }
                } else if (decode) {
                    // no style to split by: the values are already the comma-separated items
                    for (Parameter matchedEntry : matched.getEntries()) {
                        if (matcherEntry.getName().getValue().equals(matchedEntry.getName().getValue()) || parameterNameMatches(matcherEntry.getName().getValue(), matchedEntry.getName().getValue())) {
                            List<NottableString> decoded = percentDecode(matchedEntry.getValues());
                            if (decoded != matchedEntry.getValues()) {
                                matchedEntry.replaceValues(decoded);
                                matched.replaceEntry(matchedEntry);
                            }
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean isJsonObject(List<NottableString> values) {
        return values.size() == 1 && values.get(0).getValue() != null && values.get(0).getValue().startsWith("{") && JSON_VALUE.matcher(values.get(0).getValue()).matches();
    }

    /**
     * @return whether {@link #splitHeaders} would read any of these headers: one whose matcher name has the
     * {@code array} or {@code object} schema type an OpenAPI expectation gives it
     */
    public static boolean splitsHeaders(Headers matcher) {
        return matcher != null && matcher.anyKey(PathParametersDecoder::isPercentDecodedAfterSplitting);
    }

    /**
     * @return whether {@link #splitCookies} would read any of these cookies, as {@link #splitsHeaders} for headers
     */
    public static boolean splitsCookies(Cookies matcher) {
        if (matcher != null) {
            for (Map.Entry<NottableString, NottableString> matcherEntry : matcher.getMap().entrySet()) {
                if (PathParametersDecoder.isPercentDecodedAfterSplitting(matcherEntry.getKey()) && matcherEntry.getValue() instanceof NottableSchemaString) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Reads each {@code array} or {@code object} header of an OpenAPI expectation as request validation does: its
     * value split on {@code ,} and each item, key and value percent-decoded. The request is forwarded and logged as
     * received, so it is never changed.
     *
     * @return {@code matched}, or a copy whose value for each such header is its items, or one JSON object
     */
    public Headers splitHeaders(Headers matcher, Headers matched) {
        if (matcher == null || matched == null || matched.isEmpty()) {
            return matched;
        }
        Headers split = null;
        for (Header matcherEntry : matcher.getEntries()) {
            NottableString name = matcherEntry.getName();
            if (PathParametersDecoder.isPercentDecodedAfterSplitting(name)) {
                for (Header matchedEntry : matched.getEntries()) {
                    if (name.getValue().equalsIgnoreCase(matchedEntry.getName().getValue())) {
                        List<NottableString> items = splitOnCommas(matchedEntry.getValues());
                        List<NottableString> values;
                        if ("object".equals(name.getSchemaType())) {
                            String json = object(items, name.getParameterStyle() != null && name.getParameterStyle().isExplodedObjectStyle(), schema(matcherEntry.getValues()));
                            values = json != null ? Collections.singletonList(string(json)) : matchedEntry.getValues();
                        } else {
                            values = percentDecode(items);
                        }
                        if (split == null) {
                            split = matched.clone();
                        }
                        split.replaceEntry(new Header(matchedEntry.getName(), values));
                    }
                }
            }
        }
        return split != null ? split : matched;
    }

    /**
     * As {@link #splitHeaders} for cookies, whose value for each such cookie is one JSON array or object, as a cookie
     * has a single value; a cookie object is exploded ({@code k=v}) unless its style says otherwise.
     */
    public Cookies splitCookies(Cookies matcher, Cookies matched) {
        if (matcher == null || matched == null || matched.isEmpty()) {
            return matched;
        }
        Cookies split = null;
        for (Map.Entry<NottableString, NottableString> matcherEntry : matcher.getMap().entrySet()) {
            NottableString name = matcherEntry.getKey();
            if (PathParametersDecoder.isPercentDecodedAfterSplitting(name) && matcherEntry.getValue() instanceof NottableSchemaString schema) {
                for (Map.Entry<NottableString, NottableString> matchedEntry : matched.getMap().entrySet()) {
                    if (name.getValue().equalsIgnoreCase(matchedEntry.getKey().getValue()) && matchedEntry.getValue() != null && matchedEntry.getValue().getValue() != null) {
                        List<NottableString> items = splitOnCommas(Collections.singletonList(matchedEntry.getValue()));
                        String json;
                        if ("object".equals(name.getSchemaType())) {
                            json = object(items, name.getParameterStyle() == null || name.getParameterStyle().isExplodedObjectStyle(), schema);
                        } else {
                            json = schema.arrayJson(percentDecode(items));
                        }
                        if (json != null) {
                            if (split == null) {
                                split = matched.clone();
                            }
                            split.withEntry(matchedEntry.getKey(), string(json));
                        }
                    }
                }
            }
        }
        return split != null ? split : matched;
    }

    // as request validation splits a header or cookie: on every comma, keeping empty items
    private static List<NottableString> splitOnCommas(List<NottableString> values) {
        List<NottableString> items = new ArrayList<>();
        for (NottableString value : values) {
            if (value.getValue() == null) {
                continue;
            }
            for (String item : value.getValue().split(",", -1)) {
                items.add(string(item));
            }
        }
        return items;
    }

    private String object(List<NottableString> items, boolean exploded, NottableSchemaString schema) {
        return exploded ? reconstructExplodedObject(items, true, schema) : reconstructObjectFromAlternatingValues(percentDecode(items), schema);
    }

    // the schema an OpenAPI expectation gives a parameter, whose property types its object values are read as
    private static NottableSchemaString schema(List<NottableString> matcherValues) {
        return matcherValues.size() == 1 && matcherValues.get(0) instanceof NottableSchemaString schema ? schema : null;
    }

    /**
     * @return {@code values} with each value percent-decoded, keeping its optional and not flags; {@code values} itself
     * when none holds a {@code %}
     */
    static List<NottableString> percentDecode(List<NottableString> values) {
        boolean escaped = false;
        for (NottableString value : values) {
            if (value.getValue() != null && value.getValue().indexOf('%') >= 0) {
                escaped = true;
                break;
            }
        }
        if (!escaped) {
            return values;
        }
        List<NottableString> decoded = new ArrayList<>(values.size());
        for (NottableString value : values) {
            String decodedValue = PercentDecoding.decode(value.getValue());
            decoded.add(value.isOptional() ? optional(decodedValue, value.isNot()) : string(decodedValue, value.isNot()));
        }
        return decoded;
    }

    private void reconstructDeepObjectParameter(Parameter matcherEntry, Parameters matched) {
        String baseName = matcherEntry.getName().getValue();
        Pattern deepObjectPattern = Pattern.compile(Pattern.quote(baseName) + "\\[([^\\]]+)]");
        LinkedHashMap<String, String> properties = new LinkedHashMap<>();
        List<Parameter> toRemove = new ArrayList<>();
        for (Parameter matchedEntry : matched.getEntries()) {
            Matcher deepObjectMatcher = deepObjectPattern.matcher(matchedEntry.getName().getValue());
            if (deepObjectMatcher.matches()) {
                String propertyName = deepObjectMatcher.group(1);
                List<NottableString> values = matchedEntry.getValues();
                if (!values.isEmpty()) {
                    properties.put(propertyName, values.get(0).getValue());
                }
                toRemove.add(matchedEntry);
            }
        }
        if (!properties.isEmpty()) {
            for (Parameter entry : toRemove) {
                matched.remove(entry.getName().getValue());
            }
            String json = buildJsonObject(properties, schema(matcherEntry.getValues()));
            matched.withEntry(baseName, json);
        }
    }

    String reconstructExplodedObject(List<NottableString> values) {
        return reconstructExplodedObject(values, false, null);
    }

    private String reconstructExplodedObject(List<NottableString> values, boolean decode, NottableSchemaString schema) {
        LinkedHashMap<String, String> properties = new LinkedHashMap<>();
        for (NottableString value : values) {
            String val = value.getValue();
            int equalsIndex = val.indexOf('=');
            if (equalsIndex > 0) {
                String key = val.substring(0, equalsIndex);
                String propertyValue = val.substring(equalsIndex + 1);
                properties.put(decode ? PercentDecoding.decode(key) : key, decode ? PercentDecoding.decode(propertyValue) : propertyValue);
            } else {
                return null;
            }
        }
        if (properties.isEmpty()) {
            return null;
        }
        return buildJsonObject(properties, schema);
    }

    String reconstructObjectFromAlternatingValues(List<NottableString> values) {
        return reconstructObjectFromAlternatingValues(values, null);
    }

    private String reconstructObjectFromAlternatingValues(List<NottableString> values, NottableSchemaString schema) {
        if (values.size() < 2 || values.size() % 2 != 0) {
            return null;
        }
        LinkedHashMap<String, String> properties = new LinkedHashMap<>();
        for (int i = 0; i < values.size(); i += 2) {
            properties.put(values.get(i).getValue(), values.get(i + 1).getValue());
        }
        return buildJsonObject(properties, schema);
    }

    private static String buildJsonObject(LinkedHashMap<String, String> properties, NottableSchemaString schema) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            if (!first) {
                sb.append(",");
            }
            sb.append("\"").append(escapeJsonString(entry.getKey())).append("\":");
            String primitiveType = schema != null ? schema.primitivePropertyType(entry.getKey()) : null;
            if (primitiveType != null) {
                sb.append(OpenApiSchemaTypes.scalarJson(primitiveType, entry.getValue()));
            } else {
                sb.append("\"").append(escapeJsonString(entry.getValue())).append("\"");
            }
            first = false;
        }
        sb.append("}");
        return sb.toString();
    }

    private static String escapeJsonString(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    public List<NottableString> splitOnDelimiter(ParameterStyle style, String name, List<NottableString> values) {
        return splitOnDelimiter(style, name, values, Integer.MAX_VALUE);
    }

    /**
     * @return the split values, or {@code null} when there would be more than {@code maxValues} of them
     */
    public List<NottableString> splitOnDelimiter(ParameterStyle style, String name, List<NottableString> values, int maxValues) {
        if (isNotBlank(style.getRegex())) {
            String delimiter = style.getRegex().replaceAll("<name>", Matcher.quoteReplacement(Pattern.quote(name)));
            List<NottableString> splitValues = new ArrayList<>();
            for (NottableString value : values) {
                Matcher quotedValue = QUOTED_PARAMETER_VALUE.matcher(value.getValue());
                if (quotedValue.matches()) {
                    if (value.isOptional()) {
                        splitValues.add(optional(quotedValue.group(1), value.isNot()));
                    } else {
                        splitValues.add(string(quotedValue.group(1), value.isNot()));
                    }
                } else if (!JSON_VALUE.matcher(value.getValue()).matches()) {
                    String[] parts = split(delimiter, value.getValue(), remaining(maxValues, splitValues.size()));
                    if (parts == null) {
                        return null;
                    }
                    for (String splitValue : parts) {
                        if (value.isOptional()) {
                            splitValues.add(optional(splitValue, value.isNot()));
                        } else {
                            splitValues.add(string(splitValue, value.isNot()));
                        }
                    }
                }
                if (splitValues.size() > maxValues) {
                    return null;
                }
            }
            return splitValues;
        } else {
            return values.size() > maxValues ? null : values;
        }
    }

    private static int remaining(int maxValues, int used) {
        return maxValues == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxValues - used;
    }

    /**
     * Splits as {@link String#split(String)} does, removing trailing empty strings.
     *
     * @return the parts, or {@code null} when there would be more than {@code maxParts} of them
     */
    private static String[] split(String delimiter, String value, int maxParts) {
        if (maxParts == Integer.MAX_VALUE) {
            return value.split(delimiter);
        }
        if (maxParts < 0) {
            return null;
        }
        String[] parts = value.split(delimiter, maxParts + 1);
        int length = parts.length;
        if (length == maxParts + 1) {
            // the last part is the unsplit rest, which adds only trailing empty strings if it is all delimiters
            String rest = parts[maxParts];
            if ((length == 1 && rest.isEmpty()) || !onlyDelimiters(delimiter, rest)) {
                return null;
            }
            length--;
        } else if (length == 1) {
            return parts;
        }
        while (length > 0 && parts[length - 1].isEmpty()) {
            length--;
        }
        return length == parts.length ? parts : Arrays.copyOf(parts, length);
    }

    private static boolean onlyDelimiters(String delimiter, String value) {
        Matcher matcher = Pattern.compile(delimiter).matcher(value);
        int end = 0;
        while (end < value.length() && matcher.find() && matcher.start() == end && matcher.end() > end) {
            end = matcher.end();
        }
        return end == value.length();
    }

}
