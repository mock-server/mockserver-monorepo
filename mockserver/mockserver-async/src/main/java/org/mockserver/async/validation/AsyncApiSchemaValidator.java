package org.mockserver.async.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockserver.async.ReportedText;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates JSON payloads against an AsyncAPI channel's JSON Schema definition,
 * reusing {@link JsonSchemaValidator} from mockserver-core (which uses the
 * {@code com.networknt:json-schema-validator} library under the hood).
 * <p>
 * Used in two contexts:
 * <ol>
 *   <li>Validating generated example messages before publishing</li>
 *   <li>Validating consumed/recorded messages from broker subscriptions</li>
 * </ol>
 */
public class AsyncApiSchemaValidator {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncApiSchemaValidator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /**
     * Longest error text kept for one result, followed by {@code ...(<N> chars)} when cut. Errors repeat schema text
     * (a {@code const}, {@code enum}, {@code pattern} or {@code required} list) once per failing payload.
     */
    public static final int MAX_ERRORS_LENGTH = 4_000;
    /** Most error text the results of one {@link #validateAll(List)} call keep together; later results keep only their length. */
    public static final int MAX_ERRORS_CHARACTERS = 1_000_000;
    private static final int MAX_LOGGED_ERRORS_LENGTH = 100;

    private final MockServerLogger mockServerLogger;

    public AsyncApiSchemaValidator() {
        this.mockServerLogger = new MockServerLogger(AsyncApiSchemaValidator.class);
    }

    /**
     * Constructor accepting an external logger instance, consistent with
     * the codebase pattern of injecting or per-instance loggers.
     */
    public AsyncApiSchemaValidator(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    /**
     * Validate that the given JSON payload conforms to the given JSON Schema.
     *
     * @param payload the JSON payload string to validate
     * @param schema  the JSON Schema node from the AsyncAPI spec
     * @return a validation result; use {@link ValidationResult#isValid()} to check
     */
    public ValidationResult validate(String payload, JsonNode schema) {
        if (schema == null) {
            return ValidationResult.valid();
        }
        if (payload == null || payload.isBlank()) {
            return ValidationResult.invalid("payload is null or blank");
        }
        JsonSchemaValidator validator;
        try {
            validator = compile(schema);
        } catch (Exception e) {
            return schemaError(e, MAX_ERRORS_LENGTH);
        }
        return check(validator, payload, MAX_ERRORS_LENGTH);
    }

    /** A payload to validate in {@link #validateAll(List)}, and the schema to validate it against. */
    public static final class Request {
        private final String payload;
        private final JsonNode schema;

        public Request(String payload, JsonNode schema) {
            this.payload = payload;
            this.schema = schema;
        }

        public String getPayload() {
            return payload;
        }
    }

    /**
     * Validates every request, giving the same result {@link #validate(String, JsonNode)} would, in request order.
     * Requests are grouped by schema identity: each distinct schema is compiled once and dropped when its group is done,
     * so at most one compiled schema is held at a time, and a payload repeated within a group is checked once.
     * <p>
     * Groups are checked in the order their schemas first appear. Each result's errors are cut to
     * {@link #MAX_ERRORS_LENGTH} as it is produced, and once the results hold {@link #MAX_ERRORS_CHARACTERS} of error
     * text, later results keep only {@code ...(<N> chars)}, so the text held does not grow with the number of requests.
     */
    public List<ValidationResult> validateAll(List<Request> requests) {
        ValidationResult[] results = new ValidationResult[requests.size()];
        Map<JsonNode, List<Integer>> bySchema = new IdentityHashMap<>();
        List<List<Integer>> groups = new ArrayList<>();
        for (int index = 0; index < requests.size(); index++) {
            Request request = requests.get(index);
            if (request.schema == null) {
                results[index] = ValidationResult.valid();
            } else if (request.payload == null || request.payload.isBlank()) {
                results[index] = ValidationResult.invalid("payload is null or blank");
            } else {
                bySchema.computeIfAbsent(request.schema, schema -> {
                    List<Integer> group = new ArrayList<>();
                    groups.add(group);
                    return group;
                }).add(index);
            }
        }
        bySchema.clear();
        long errorCharacters = 0;
        for (List<Integer> group : groups) {
            JsonSchemaValidator validator = null;
            ValidationResult compileError = null;
            try {
                validator = compile(requests.get(group.get(0)).schema);
            } catch (Exception e) {
                compileError = schemaError(e, room(errorCharacters));
                errorCharacters += compileError.errors.length();
            }
            Map<String, ValidationResult> byPayload = new HashMap<>();
            for (int index : group) {
                String payload = requests.get(index).payload;
                ValidationResult result = compileError != null ? compileError : byPayload.get(payload);
                if (result == null) {
                    result = check(validator, payload, room(errorCharacters));
                    if (!result.valid) {
                        errorCharacters += result.errors.length();
                    }
                    byPayload.put(payload, result);
                }
                results[index] = result;
            }
        }
        return Arrays.asList(results);
    }

    private static int room(long errorCharacters) {
        return (int) Math.max(0, Math.min(MAX_ERRORS_LENGTH, MAX_ERRORS_CHARACTERS - errorCharacters));
    }

    JsonSchemaValidator compile(JsonNode schema) throws Exception {
        return new JsonSchemaValidator(mockServerLogger, MAPPER.writeValueAsString(schema));
    }

    private static ValidationResult check(JsonSchemaValidator validator, String payload, int limit) {
        try {
            String errors = validator.isValid(payload, false);
            if (errors.isEmpty()) {
                return ValidationResult.valid();
            } else {
                LOG.debug("Schema validation failed: {}", ReportedText.cut(errors, MAX_LOGGED_ERRORS_LENGTH));
                return ValidationResult.invalid(ReportedText.cut(errors, limit));
            }
        } catch (Exception e) {
            return schemaError(e, limit);
        }
    }

    private static ValidationResult schemaError(Exception e, int limit) {
        LOG.warn("Schema validation error: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_ERRORS_LENGTH));
        return ValidationResult.invalid(ReportedText.cut("schema validation error: " + e.getMessage(), limit));
    }

    /**
     * Result of a schema validation.
     */
    public static class ValidationResult {
        private final boolean valid;
        private final String errors;

        private ValidationResult(boolean valid, String errors) {
            this.valid = valid;
            this.errors = errors;
        }

        public static ValidationResult valid() {
            return new ValidationResult(true, null);
        }

        public static ValidationResult invalid(String errors) {
            return new ValidationResult(false, errors);
        }

        public boolean isValid() {
            return valid;
        }

        public String getErrors() {
            return errors;
        }
    }
}
