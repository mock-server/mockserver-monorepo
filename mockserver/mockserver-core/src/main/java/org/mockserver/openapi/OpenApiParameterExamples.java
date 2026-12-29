package org.mockserver.openapi;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.Parameter.StyleEnum;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.openapi.examples.BoundedExampleWriter;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.openapi.examples.models.StringExample;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.url.PercentDecoding;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

import static org.slf4j.event.Level.WARN;

/**
 * Shared, side-effect-free helper for deriving concrete example parameter values from an OpenAPI
 * {@link Operation} and applying them to an example {@link HttpRequest}.
 * <p>
 * The value-resolution order mirrors the OpenAPI specification's example precedence:
 * <ol>
 *     <li>the parameter's explicit {@code example};</li>
 *     <li>the first entry in the parameter's {@code examples} map;</li>
 *     <li>the schema's OpenAPI 3.1 {@code const}, or no value when it is {@code null};</li>
 *     <li>the schema's {@code default};</li>
 *     <li>the first non-null {@code enum} value, or no value when every member is {@code null};</li>
 *     <li>a value generated from the schema via {@link ExampleBuilder#fromSchema};</li>
 *     <li>for required parameters only, the literal {@code "example"} so the request is well-formed.</li>
 * </ol>
 * An {@code array} or {@code object} value is written into the request with the parameter's
 * {@code style} and {@code explode}, as {@link OpenApiStyleParameterDeserializer} reads it back: for
 * example {@code ids=1&ids=2} for an exploded {@code form} array and {@code filter[min]=1} for a
 * {@code deepObject}. In a path, header or cookie each item, key and value is percent-encoded first, as
 * {@link #percentEncode} describes, so a separator inside one cannot split it. {@link #getParameterExampleValue}
 * still gives such a value as JSON.
 * <p>
 * Used by {@link OpenApiContractTest}, {@link OpenApiResiliencyTest} (indirectly via the contract
 * test), and {@link OpenAPIConverter} so the logic lives in exactly one place.
 */
public final class OpenApiParameterExamples {

    private static final ObjectWriter OBJECT_WRITER = ObjectMapperFactory
        .createObjectMapper(new JsonNodeExampleSerializer())
        .writerWithDefaultPrettyPrinter();
    // reads back a generated example with each number as written, such as 1.50
    private static final ObjectMapper EXACT_READER = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .nodeFactory(JsonNodeFactory.withExactBigDecimals(true))
        .build();
    private static final MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(OpenApiParameterExamples.class);
    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    /**
     * An example value as text, and as a JSON tree when it is an array or object.
     */
    private record ParameterExample(String text, JsonNode value) {
        static ParameterExample of(String text) {
            return text != null ? new ParameterExample(text, null) : null;
        }
    }

    private OpenApiParameterExamples() {
    }

    /**
     * Resolves an example string value for a single parameter, or {@code null} when no value can be
     * derived and the parameter is not required.
     */
    public static String getParameterExampleValue(Parameter param, OpenAPI openAPI) {
        return getParameterExampleValue(param, openAPI, null);
    }

    public static String getParameterExampleValue(Parameter param, OpenAPI openAPI, GenerationOptions generationOptions) {
        return getParameterExampleValue(param, openAPI, generationOptions, null);
    }

    /**
     * As {@link #getParameterExampleValue(Parameter, OpenAPI, GenerationOptions)} but resolving the
     * {@code generateRealisticExampleValues} default from a caller-supplied {@link Configuration}
     * instance. A {@code null} {@code configuration} keeps the static-store behaviour.
     */
    public static String getParameterExampleValue(Parameter param, OpenAPI openAPI, GenerationOptions generationOptions, Configuration configuration) {
        ParameterExample example = parameterExample(param, openAPI, generationOptions, configuration);
        return example != null ? example.text() : null;
    }

    @SuppressWarnings("rawtypes")
    private static ParameterExample parameterExample(Parameter param, OpenAPI openAPI, GenerationOptions generationOptions, Configuration configuration) {
        if (param == null) {
            return null;
        }
        // 1. explicit example on the parameter
        if (param.getExample() != null) {
            return authored(param.getSchema(), param.getExample(), generationOptions);
        }
        // 2. examples map
        if (param.getExamples() != null && !param.getExamples().isEmpty()) {
            io.swagger.v3.oas.models.examples.Example example = param.getExamples().values().iterator().next();
            if (example != null && example.getValue() != null) {
                return authored(param.getSchema(), example.getValue(), generationOptions);
            }
        }
        // 3. generate from schema
        if (param.getSchema() != null) {
            Schema schema = param.getSchema();
            // OpenAPI 3.1 const: the only value the schema allows; a null const leaves the parameter out
            if (schema.getConst() != null) {
                return schema.getConst() instanceof JsonNode node && node.isNull() ? null : authored(schema, schema.getConst(), generationOptions);
            }
            // schema default
            if (schema.getDefault() != null) {
                return authored(schema, schema.getDefault(), generationOptions);
            }
            // schema enum: its first non-null member; a parameter whose members are all null is left out
            List<?> enumMembers = ExampleBuilder.enumMembers(schema);
            if (enumMembers != null && !enumMembers.isEmpty()) {
                Object member = enumMembers.stream().filter(Objects::nonNull).findFirst().orElse(null);
                return member != null ? authored(schema, member, generationOptions) : null;
            }
            // generate from type; an example over its own limit is left unset, as elsewhere
            try {
                Example generatedExample = ExampleBuilder.fromSchema(
                    schema,
                    openAPI != null && openAPI.getComponents() != null ? openAPI.getComponents().getSchemas() : null,
                    generationOptions,
                    ExampleBuilder.Direction.REQUEST,
                    configuration
                );
                if (generatedExample instanceof StringExample) {
                    return ParameterExample.of(GenerationOptions.keep(generationOptions, ((StringExample) generatedExample).getValue()));
                } else if (generatedExample != null) {
                    String json = serialise(generatedExample, generationOptions);
                    return new ParameterExample(json, containerOrNull(json));
                }
            } catch (GeneratedExampleTooLargeException tooLarge) {
                if (tooLarge.isImportTotalExceeded()) {
                    throw tooLarge;
                }
                if (MOCK_SERVER_LOGGER.isEnabledForInstance(WARN)) {
                    MOCK_SERVER_LOGGER.logEvent(
                        new LogEntry()
                            .setLogLevel(WARN)
                            .setMessageFormat("unable to generate example for {} parameter {}, leaving it unset because:{}")
                            .setArguments(param.getIn(), param.getName(), tooLarge.getMessage())
                    );
                }
            }
        }
        // 4. only emit a value for required parameters
        if (Boolean.TRUE.equals(param.getRequired())) {
            return ParameterExample.of("example");
        }
        return null;
    }

    /**
     * Substitutes example values for any {@code path} parameters declared on the operation into the
     * path template. Any path placeholder left unresolved (declared implicitly or with no derivable
     * value) is replaced with the literal {@code "example"} so the resulting path is well-formed.
     */
    public static String resolvePath(String pathTemplate, Operation operation, OpenAPI openAPI) {
        return resolvePath(pathTemplate, operation, openAPI, null);
    }

    public static String resolvePath(String pathTemplate, Operation operation, OpenAPI openAPI, GenerationOptions generationOptions) {
        return resolvePath(pathTemplate, operation, openAPI, generationOptions, null);
    }

    public static String resolvePath(String pathTemplate, Operation operation, OpenAPI openAPI, GenerationOptions generationOptions, Configuration configuration) {
        String resolved = pathTemplate;
        if (operation != null && operation.getParameters() != null) {
            for (Parameter param : operation.getParameters()) {
                if ("path".equals(param.getIn())) {
                    String exampleValue = pathValue(param, parameterExample(param, openAPI, generationOptions, configuration));
                    if (exampleValue == null) {
                        exampleValue = "example";
                    }
                    resolved = resolved.replace("{" + param.getName() + "}", exampleValue);
                }
            }
        }
        // any remaining unresolved path placeholders
        resolved = resolved.replaceAll("\\{[^}]+}", "example");
        return resolved;
    }

    /**
     * Applies example {@code query}, {@code header}, and {@code cookie} parameter values declared on
     * the operation to the given request. Path parameters are resolved separately via
     * {@link #resolvePath}. Mutates and returns {@code request} for fluent chaining.
     */
    public static HttpRequest applyExampleParameters(HttpRequest request, Operation operation, OpenAPI openAPI, GenerationOptions generationOptions) {
        return applyExampleParameters(request, operation, openAPI, generationOptions, null);
    }

    public static HttpRequest applyExampleParameters(HttpRequest request, Operation operation, OpenAPI openAPI, GenerationOptions generationOptions, Configuration configuration) {
        if (request == null || operation == null || operation.getParameters() == null) {
            return request;
        }
        for (Parameter param : operation.getParameters()) {
            String in = param.getIn();
            if (in == null) {
                continue;
            }
            if (!"query".equals(in) && !"header".equals(in) && !"cookie".equals(in)) {
                // "path" handled by resolvePath; ignore any unknown location
                continue;
            }
            ParameterExample example = parameterExample(param, openAPI, generationOptions, configuration);
            if (example == null || isOptionalAndEmpty(param, example)) {
                continue;
            }
            switch (in) {
                case "query":
                    applyQueryParameter(request, param, example);
                    break;
                case "header":
                    request.withHeader(param.getName(), headerOrCookieValue(param, example));
                    break;
                default:
                    request.withCookie(param.getName(), headerOrCookieValue(param, example));
                    break;
            }
        }
        return request;
    }

    /**
     * @return the value that replaces {@code {name}} in the path: an array or object with its {@code simple},
     * {@code label} or {@code matrix} style, any other value as its text
     */
    private static String pathValue(Parameter param, ParameterExample example) {
        if (example == null) {
            return null;
        }
        JsonNode value = styledValue(param, example);
        if (value == null) {
            return example.text();
        }
        StyleEnum style = OpenApiStyleParameterDeserializer.effectiveStyle(param, "path");
        boolean explode = OpenApiStyleParameterDeserializer.effectiveExplode(param, style);
        List<String> tokens = tokens(value, explode, encoder("path", style == StyleEnum.LABEL && explode ? "." : "", Boolean.TRUE.equals(param.getAllowReserved())));
        if (tokens.isEmpty()) {
            // the specification's empty forms: ";name", "." and, for simple, nothing
            return style == StyleEnum.MATRIX ? ";" + param.getName() : style == StyleEnum.LABEL ? "." : "";
        }
        switch (style) {
            case LABEL:
                return "." + String.join(explode ? "." : ",", tokens);
            case MATRIX:
                if (explode) {
                    StringBuilder matrix = new StringBuilder();
                    for (String token : tokens) {
                        matrix.append(';').append(value.isArray() ? param.getName() + "=" + token : token);
                    }
                    return matrix.toString();
                }
                return ";" + param.getName() + "=" + String.join(",", tokens);
            default:
                return String.join(",", tokens);
        }
    }

    /**
     * @return the value of the header or cookie: an array or object as {@code simple} style, comma-separated, any other
     * value as its text
     */
    private static String headerOrCookieValue(Parameter param, ParameterExample example) {
        JsonNode value = styledValue(param, example);
        if (value == null) {
            return example.text();
        }
        StyleEnum style = OpenApiStyleParameterDeserializer.effectiveStyle(param, param.getIn());
        boolean explode = OpenApiStyleParameterDeserializer.effectiveExplode(param, style);
        return String.join(",", tokens(value, explode, encoder(param.getIn(), value.isObject() && explode ? "=" : "", false)));
    }

    /**
     * Adds an array or object query parameter with its {@code form}, {@code spaceDelimited}, {@code pipeDelimited} or
     * {@code deepObject} style, and any other value as its text.
     */
    private static void applyQueryParameter(HttpRequest request, Parameter param, ParameterExample example) {
        JsonNode value = styledValue(param, example);
        String name = param.getName();
        if (value == null) {
            request.withQueryStringParameter(name, example.text());
            return;
        }
        StyleEnum style = OpenApiStyleParameterDeserializer.effectiveStyle(param, "query");
        boolean explode = OpenApiStyleParameterDeserializer.effectiveExplode(param, style);
        if (value.isEmpty()) {
            request.withQueryStringParameter(name, "");
        } else if (value.isObject() && style == StyleEnum.DEEPOBJECT) {
            value.properties().forEach(field -> request.withQueryStringParameter(name + "[" + field.getKey() + "]", token(field.getValue())));
        } else if (value.isObject() && style == StyleEnum.FORM && explode) {
            value.properties().forEach(field -> request.withQueryStringParameter(field.getKey(), token(field.getValue())));
        } else if (value.isArray() && (explode || style == StyleEnum.DEEPOBJECT)) {
            request.withQueryStringParameter(name, tokens(value, true, UnaryOperator.identity()).toArray(new String[0]));
        } else {
            String delimiter = style == StyleEnum.SPACEDELIMITED ? " " : style == StyleEnum.PIPEDELIMITED ? "|" : ",";
            request.withQueryStringParameter(name, String.join(delimiter, tokens(value, false, UnaryOperator.identity())));
        }
    }

    /**
     * @return whether the parameter is optional and its example is an empty array or object, such as {@code default: []},
     * so the request leaves it out
     */
    private static boolean isOptionalAndEmpty(Parameter param, ParameterExample example) {
        JsonNode value = styledValue(param, example);
        return value != null && value.isEmpty() && !Boolean.TRUE.equals(param.getRequired());
    }

    /**
     * @return the example as a JSON array or object when the parameter's schema is of that type, so the value is written
     * with the parameter's style; {@code null} for any other value, and for a parameter described by {@code content},
     * whose value is written as its text
     */
    private static JsonNode styledValue(Parameter param, ParameterExample example) {
        JsonNode value = example.value();
        if (value == null || param.getSchema() == null) {
            return null;
        }
        String type = OpenApiStyleParameterDeserializer.primaryType(param.getSchema());
        return "array".equals(type) && value.isArray() || "object".equals(type) && value.isObject() ? value : null;
    }

    /**
     * @return the items of an array; for an object, its {@code name=value} pairs when exploded, else its names and values
     * in turn; each item, name and value passed through {@code encode} first
     */
    private static List<String> tokens(JsonNode value, boolean explode, UnaryOperator<String> encode) {
        List<String> tokens = new ArrayList<>();
        if (value.isArray()) {
            value.forEach(item -> tokens.add(encode.apply(token(item))));
        } else {
            for (Map.Entry<String, JsonNode> field : value.properties()) {
                if (explode) {
                    tokens.add(encode.apply(field.getKey()) + "=" + encode.apply(token(field.getValue())));
                } else {
                    tokens.add(encode.apply(field.getKey()));
                    tokens.add(encode.apply(token(field.getValue())));
                }
            }
        }
        return tokens;
    }

    private static UnaryOperator<String> encoder(String in, String separators, boolean allowReserved) {
        return token -> percentEncode(token, in, separators, allowReserved);
    }

    /**
     * Percent-encodes, as UTF-8, each character of an item, key or value that is not ASCII unreserved and that the
     * location cannot carry as it is, plus the style's own {@code separators}. That goes beyond RFC 6570, which leaves
     * an unreserved separator such as {@code .} as it is, so the joined value splits back unambiguously. A path keeps
     * {@code : @ ! $ & ' ( ) * +}, which a segment allows and no style uses. A header keeps space and every other
     * visible ASCII character except {@code %} and {@code ,}; a cookie also encodes space and {@code ; " \}. A path
     * parameter with {@code allowReserved} also keeps {@code , ; =} and existing {@code %XX} escapes, as OpenAPI 3.2
     * defines it.
     */
    static String percentEncode(String token, String in, String separators, boolean allowReserved) {
        StringBuilder encoded = null;
        for (int i = 0; i < token.length(); ) {
            int codePoint = token.codePointAt(i);
            int length = Character.charCount(codePoint);
            boolean keep = separators.indexOf(codePoint) < 0 && keeps(codePoint, in)
                || allowReserved && (",;=".indexOf(codePoint) >= 0 || codePoint == '%' && isEscape(token, i));
            if (!keep && encoded == null) {
                encoded = new StringBuilder(token.length() + 16).append(token, 0, i);
            }
            if (encoded != null) {
                if (keep) {
                    encoded.appendCodePoint(codePoint);
                } else {
                    for (byte octet : token.substring(i, i + length).getBytes(StandardCharsets.UTF_8)) {
                        encoded.append('%').append(HEX_DIGITS[(octet >> 4) & 0xF]).append(HEX_DIGITS[octet & 0xF]);
                    }
                }
            }
            i += length;
        }
        return encoded != null ? encoded.toString() : token;
    }

    private static boolean keeps(int codePoint, String in) {
        if (codePoint >= 'a' && codePoint <= 'z' || codePoint >= 'A' && codePoint <= 'Z' || codePoint >= '0' && codePoint <= '9'
            || codePoint == '-' || codePoint == '.' || codePoint == '_' || codePoint == '~') {
            return true;
        }
        if ("path".equals(in)) {
            return ":@!$&'()*+".indexOf(codePoint) >= 0;
        }
        if ("cookie".equals(in)) {
            return codePoint > ' ' && codePoint < 0x7F && "%,;\"\\".indexOf(codePoint) < 0;
        }
        return codePoint >= ' ' && codePoint < 0x7F && "%,".indexOf(codePoint) < 0;
    }

    private static boolean isEscape(String token, int index) {
        return index + 2 < token.length() && PercentDecoding.hexDigit(token.charAt(index + 1)) >= 0 && PercentDecoding.hexDigit(token.charAt(index + 2)) >= 0;
    }

    /**
     * @return a scalar as its text, null as empty, and a nested array or object, which no style defines, as JSON
     */
    private static String token(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isValueNode() ? node.asText() : node.toString();
    }

    /**
     * @return an example written in the spec, or a schema default, const or enum member: a string, number or boolean as
     * its text, a date, date-time or byte string as its text, and an array or object as JSON with the tree kept
     */
    private static ParameterExample authored(Schema<?> schema, Object value, GenerationOptions generationOptions) {
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return ParameterExample.of(GenerationOptions.keep(generationOptions, String.valueOf(value)));
        }
        JsonNode node = ExampleBuilder.enumMemberNode(schema, value);
        String text = GenerationOptions.keep(generationOptions, node.isTextual() ? node.textValue() : node.toString());
        return new ParameterExample(text, node.isContainerNode() ? node : null);
    }

    private static JsonNode containerOrNull(String json) {
        try {
            JsonNode node = EXACT_READER.readTree(json);
            return node != null && node.isContainerNode() ? node : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    @SuppressWarnings("rawtypes")
    private static String serialise(Object example, GenerationOptions generationOptions) {
        try {
            return BoundedExampleWriter.writeJson(OBJECT_WRITER, example, generationOptions);
        } catch (GeneratedExampleTooLargeException tooLarge) {
            throw tooLarge;
        } catch (Exception | StackOverflowError failure) {
            return String.valueOf(example);
        }
    }
}
