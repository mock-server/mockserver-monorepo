package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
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

import java.util.List;
import java.util.Objects;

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
 * Used by {@link OpenApiContractTest}, {@link OpenApiResiliencyTest} (indirectly via the contract
 * test), and {@link OpenAPIConverter} so the logic lives in exactly one place.
 */
public final class OpenApiParameterExamples {

    private static final ObjectWriter OBJECT_WRITER = ObjectMapperFactory
        .createObjectMapper(new JsonNodeExampleSerializer())
        .writerWithDefaultPrettyPrinter();
    private static final MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(OpenApiParameterExamples.class);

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
    @SuppressWarnings("rawtypes")
    public static String getParameterExampleValue(Parameter param, OpenAPI openAPI, GenerationOptions generationOptions, Configuration configuration) {
        if (param == null) {
            return null;
        }
        // 1. explicit example on the parameter
        if (param.getExample() != null) {
            return GenerationOptions.keep(generationOptions, String.valueOf(param.getExample()));
        }
        // 2. examples map
        if (param.getExamples() != null && !param.getExamples().isEmpty()) {
            io.swagger.v3.oas.models.examples.Example example = param.getExamples().values().iterator().next();
            if (example != null && example.getValue() != null) {
                return GenerationOptions.keep(generationOptions, String.valueOf(example.getValue()));
            }
        }
        // 3. generate from schema
        if (param.getSchema() != null) {
            Schema schema = param.getSchema();
            // OpenAPI 3.1 const: the only value the schema allows; a null const leaves the parameter out
            if (schema.getConst() != null) {
                return schema.getConst() instanceof JsonNode node && node.isNull() ? null : GenerationOptions.keep(generationOptions, parameterText(schema, schema.getConst()));
            }
            // schema default
            if (schema.getDefault() != null) {
                return GenerationOptions.keep(generationOptions, parameterText(schema, schema.getDefault()));
            }
            // schema enum: its first non-null member; a parameter whose members are all null is left out
            List<?> enumMembers = ExampleBuilder.enumMembers(schema);
            if (enumMembers != null && !enumMembers.isEmpty()) {
                Object member = enumMembers.stream().filter(Objects::nonNull).findFirst().orElse(null);
                return member != null ? GenerationOptions.keep(generationOptions, parameterText(schema, member)) : null;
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
                    return GenerationOptions.keep(generationOptions, ((StringExample) generatedExample).getValue());
                } else if (generatedExample != null) {
                    return serialise(generatedExample, generationOptions);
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
            return "example";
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
                    String exampleValue = getParameterExampleValue(param, openAPI, generationOptions, configuration);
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
            switch (in) {
                case "query": {
                    String exampleValue = getParameterExampleValue(param, openAPI, generationOptions, configuration);
                    if (exampleValue != null) {
                        request.withQueryStringParameter(param.getName(), exampleValue);
                    }
                    break;
                }
                case "header": {
                    String exampleValue = getParameterExampleValue(param, openAPI, generationOptions, configuration);
                    if (exampleValue != null) {
                        request.withHeader(param.getName(), exampleValue);
                    }
                    break;
                }
                case "cookie": {
                    String exampleValue = getParameterExampleValue(param, openAPI, generationOptions, configuration);
                    if (exampleValue != null) {
                        request.withCookie(param.getName(), exampleValue);
                    }
                    break;
                }
                default:
                    // "path" handled by resolvePath; ignore any unknown location
                    break;
            }
        }
        return request;
    }

    /**
     * @return a default or enum member as the text it was written as: a date, date-time or byte string
     * as its text, an object or array as JSON
     */
    private static String parameterText(Schema<?> schema, Object value) {
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        JsonNode node = ExampleBuilder.enumMemberNode(schema, value);
        return node.isTextual() ? node.textValue() : node.toString();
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
