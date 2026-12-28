package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import org.apache.commons.lang3.tuple.Pair;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.BoundedExampleWriter;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.BoundedValidationErrors;

import java.util.*;
import java.util.function.Function;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.openapi.OpenAPIParser.buildOpenAPI;
import static org.mockserver.openapi.OpenAPIParser.mapOperations;
import static org.slf4j.event.Level.WARN;

/**
 * Given an OpenAPI spec, builds representative example requests for each operation,
 * sends them via an injected HTTP-send function, and validates each response against the spec.
 * <p>
 * The class is HTTP-client-agnostic; the caller wires in the real client via the
 * {@code httpSender} function passed to {@link #runContractTests}.
 */
public class OpenApiContractTest {

    private static final ObjectWriter OBJECT_WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writerWithDefaultPrettyPrinter();
    private final MockServerLogger mockServerLogger;
    private final Configuration configuration;

    public OpenApiContractTest(MockServerLogger mockServerLogger) {
        this(mockServerLogger, null);
    }

    /**
     * @param configuration whose forwardProxyBlockPrivateNetworks applies to fetching the spec, and whose
     *                      generateRealisticExampleValues applies to the example requests; null for the global properties
     */
    public OpenApiContractTest(MockServerLogger mockServerLogger, Configuration configuration) {
        this.mockServerLogger = mockServerLogger;
        this.configuration = configuration;
    }

    /**
     * Runs contract tests for each operation in the spec.
     *
     * @param specUrlOrPayload URL, file path, or inline JSON/YAML of the OpenAPI spec
     * @param baseUrl          base URL of the service under test (e.g. "http://localhost:8080")
     * @param operationIdFilter optional filter to test only a specific operation
     * @param httpSender       function that sends an HttpRequest and returns an HttpResponse
     * @return list of per-operation results; every operation passes or fails as validated, but once the errors kept
     * for the whole run reach {@code maxJsonSchemaErrorCharacters} each later error is only counted
     */
    public List<ContractTestResult> runContractTests(
        String specUrlOrPayload,
        String baseUrl,
        String operationIdFilter,
        Function<HttpRequest, HttpResponse> httpSender
    ) {
        List<ContractTestResult> results = new ArrayList<>();
        OpenAPI openAPI = buildOpenAPI(specUrlOrPayload, mockServerLogger, configuration);
        // every result keeps its example request, so all the examples of one run share one total
        GenerationOptions generationOptions = GenerationOptions.forImport(null, null, configuration);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

        // A valid OpenAPI document may have no paths (e.g. a webhooks-only or components-only spec)
        if (openAPI.getPaths() == null) {
            return results;
        }

        // Iterate over all paths and operations
        for (Map.Entry<String, io.swagger.v3.oas.models.PathItem> pathEntry : openAPI.getPaths().entrySet()) {
            String pathTemplate = pathEntry.getKey();
            io.swagger.v3.oas.models.PathItem pathItem = pathEntry.getValue();

            for (Pair<String, Operation> methodOp : mapOperations(pathItem)) {
                String method = methodOp.getLeft();
                Operation operation = methodOp.getRight();
                String operationId = operation.getOperationId();

                // Apply filter
                if (isNotBlank(operationIdFilter) && !operationIdFilter.equals(operationId)) {
                    continue;
                }

                try {
                    HttpRequest exampleRequest = buildExampleRequest(openAPI, method, pathTemplate, operation, generationOptions);
                    HttpResponse response = httpSender.apply(exampleRequest);

                    // Validate the response
                    List<String> responseErrors = OpenAPIResponseValidator.validate(
                        specUrlOrPayload, operationId, response, mockServerLogger, configuration
                    );

                    int statusCode = response.getStatusCode() != null ? response.getStatusCode() : 0;
                    boolean passed = responseErrors.isEmpty();

                    results.add(new ContractTestResult(
                        operationId, method, pathTemplate, exampleRequest,
                        statusCode, passed, BoundedValidationErrors.within(budget, responseErrors)
                    ));
                } catch (Exception e) {
                    results.add(new ContractTestResult(
                        operationId, method, pathTemplate, null,
                        0, false,
                        BoundedValidationErrors.within(budget, Collections.singletonList(OpenAPIValidationErrors.unexpectedError(
                            "contract test for operation " + operationId + " (" + method.toUpperCase() + " " + pathTemplate + ")", e, mockServerLogger)))
                    ));
                }
            }
        }
        return results;
    }

    /**
     * Builds an example HttpRequest for the given operation, including path parameters,
     * query parameters, required headers, and a request body.
     */
    HttpRequest buildExampleRequest(OpenAPI openAPI, String method, String pathTemplate, Operation operation) {
        return buildExampleRequest(openAPI, method, pathTemplate, operation, null);
    }

    HttpRequest buildExampleRequest(OpenAPI openAPI, String method, String pathTemplate, Operation operation, GenerationOptions generationOptions) {
        // Resolve path parameters (shared with OpenAPIConverter via OpenApiParameterExamples)
        String resolvedPath = OpenApiParameterExamples.resolvePath(pathTemplate, operation, openAPI, generationOptions, configuration);

        HttpRequest httpRequest = request()
            .withMethod(method)
            .withPath(resolvedPath);

        // Add query/header/cookie example parameters
        OpenApiParameterExamples.applyExampleParameters(httpRequest, operation, openAPI, generationOptions, configuration);

        // Add request body
        RequestBody requestBody = operation.getRequestBody();
        if (requestBody != null && requestBody.getContent() != null && !requestBody.getContent().isEmpty()) {
            // Prefer application/json
            Map.Entry<String, MediaType> contentEntry = null;
            if (requestBody.getContent().containsKey("application/json")) {
                contentEntry = new AbstractMap.SimpleEntry<>("application/json", requestBody.getContent().get("application/json"));
            } else {
                contentEntry = requestBody.getContent().entrySet().iterator().next();
            }

            httpRequest.withHeader("content-type", contentEntry.getKey());
            MediaType mediaType = contentEntry.getValue();
            if (mediaType != null && mediaType.getSchema() != null) {
                String bodyString = generateExampleBody(mediaType, openAPI, generationOptions);
                if (bodyString != null) {
                    httpRequest.withBody(bodyString);
                }
            }
        }

        return httpRequest;
    }

    private String generateExampleBody(MediaType mediaType, OpenAPI openAPI, GenerationOptions generationOptions) {
        try {
            return buildExampleBody(mediaType, openAPI, generationOptions);
        } catch (GeneratedExampleTooLargeException tooLarge) {
            // over the run's total: fail this operation; over this body's own limit: send it without a body
            if (tooLarge.isImportTotalExceeded()) {
                throw tooLarge;
            }
            if (mockServerLogger.isEnabledForInstance(WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(WARN)
                        .setMessageFormat("leaving contract test request body unset because:{}")
                        .setArguments(tooLarge.getMessage())
                );
            }
            return null;
        }
    }

    @SuppressWarnings("rawtypes")
    private String buildExampleBody(MediaType mediaType, OpenAPI openAPI, GenerationOptions generationOptions) {
        // 1. Check inline example
        if (mediaType.getExample() != null) {
            return serialise(mediaType.getExample(), generationOptions);
        }
        // 2. Check examples map
        if (mediaType.getExamples() != null && !mediaType.getExamples().isEmpty()) {
            io.swagger.v3.oas.models.examples.Example example = mediaType.getExamples().values().iterator().next();
            if (example != null && example.getValue() != null) {
                return serialise(example.getValue(), generationOptions);
            }
        }
        // 3. Generate from schema
        Schema schema = mediaType.getSchema();
        if (schema != null) {
            // Check schema example
            if (schema.getExample() != null) {
                return serialise(schema.getExample(), generationOptions);
            }
            // Generate from ExampleBuilder
            Map<String, Schema> definitions = openAPI.getComponents() != null ? openAPI.getComponents().getSchemas() : null;
            Example generatedExample = ExampleBuilder.fromSchema(schema, definitions, generationOptions, ExampleBuilder.Direction.REQUEST, configuration);
            if (generatedExample != null) {
                return serialiseGenerated(generatedExample, generationOptions);
            }
        }
        return null;
    }

    // an author example is copied into every request that uses it, so each copy is charged to the run's total
    private String serialise(Object example, GenerationOptions generationOptions) {
        try {
            return BoundedExampleWriter.writeAuthorJson(OBJECT_WRITER, example, generationOptions);
        } catch (GeneratedExampleTooLargeException tooLarge) {
            throw tooLarge;
        } catch (Exception | StackOverflowError failure) {
            return GenerationOptions.keep(generationOptions, String.valueOf(example));
        }
    }

    private String serialiseGenerated(Example example, GenerationOptions generationOptions) {
        try {
            return BoundedExampleWriter.writeJson(OBJECT_WRITER, example, generationOptions);
        } catch (GeneratedExampleTooLargeException tooLarge) {
            throw tooLarge;
        } catch (Exception | StackOverflowError failure) {
            return GenerationOptions.keep(generationOptions, String.valueOf(example));
        }
    }

    /**
     * Structured result for a single contract test operation.
     */
    public static class ContractTestResult {
        private final String operationId;
        private final String method;
        private final String path;
        private final HttpRequest requestSent;
        private final int statusCodeReceived;
        private final boolean passed;
        private final List<String> validationErrors;

        public ContractTestResult(String operationId, String method, String path, HttpRequest requestSent,
                                  int statusCodeReceived, boolean passed, List<String> validationErrors) {
            this.operationId = operationId;
            this.method = method;
            this.path = path;
            this.requestSent = requestSent;
            this.statusCodeReceived = statusCodeReceived;
            this.passed = passed;
            this.validationErrors = validationErrors;
        }

        public String getOperationId() {
            return operationId;
        }

        public String getMethod() {
            return method;
        }

        public String getPath() {
            return path;
        }

        public HttpRequest getRequestSent() {
            return requestSent;
        }

        public int getStatusCodeReceived() {
            return statusCodeReceived;
        }

        public boolean isPassed() {
            return passed;
        }

        public List<String> getValidationErrors() {
            return validationErrors;
        }
    }
}
