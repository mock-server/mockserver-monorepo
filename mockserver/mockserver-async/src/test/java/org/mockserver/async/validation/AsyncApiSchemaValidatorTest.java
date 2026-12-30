package org.mockserver.async.validation;

import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

/**
 * Tests for {@link AsyncApiSchemaValidator}.
 */
public class AsyncApiSchemaValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final AsyncApiSchemaValidator validator = new AsyncApiSchemaValidator();

    @Test
    public void shouldAcceptValidPayload() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"name\": {\"type\": \"string\"}, \"age\": {\"type\": \"integer\"}}, \"required\": [\"name\"]}"
        );

        AsyncApiSchemaValidator.ValidationResult result = validator.validate(
            "{\"name\": \"Alice\", \"age\": 30}", schema);

        assertThat(result.isValid(), is(true));
    }

    @Test
    public void shouldRejectMissingRequiredField() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"name\": {\"type\": \"string\"}}, \"required\": [\"name\"]}"
        );

        AsyncApiSchemaValidator.ValidationResult result = validator.validate("{}", schema);

        assertThat(result.isValid(), is(false));
        assertThat(result.getErrors(), containsString("name"));
    }

    @Test
    public void shouldRejectWrongType() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"count\": {\"type\": \"integer\"}}}"
        );

        AsyncApiSchemaValidator.ValidationResult result = validator.validate(
            "{\"count\": \"not-a-number\"}", schema);

        assertThat(result.isValid(), is(false));
    }

    @Test
    public void shouldAcceptValidEnum() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"status\": {\"type\": \"string\", \"enum\": [\"active\", \"inactive\"]}}}"
        );

        AsyncApiSchemaValidator.ValidationResult result = validator.validate(
            "{\"status\": \"active\"}", schema);

        assertThat(result.isValid(), is(true));
    }

    @Test
    public void shouldRejectInvalidEnum() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"status\": {\"type\": \"string\", \"enum\": [\"active\", \"inactive\"]}}}"
        );

        AsyncApiSchemaValidator.ValidationResult result = validator.validate(
            "{\"status\": \"unknown\"}", schema);

        assertThat(result.isValid(), is(false));
    }

    @Test
    public void shouldAcceptWhenNoSchema() {
        AsyncApiSchemaValidator.ValidationResult result = validator.validate("{\"any\": \"thing\"}", null);
        assertThat(result.isValid(), is(true));
    }

    @Test
    public void shouldRejectNullPayload() throws Exception {
        JsonNode schema = MAPPER.readTree("{\"type\": \"object\"}");
        AsyncApiSchemaValidator.ValidationResult result = validator.validate(null, schema);
        assertThat(result.isValid(), is(false));
    }

    @Test
    public void shouldRejectBlankPayload() throws Exception {
        JsonNode schema = MAPPER.readTree("{\"type\": \"object\"}");
        AsyncApiSchemaValidator.ValidationResult result = validator.validate("   ", schema);
        assertThat(result.isValid(), is(false));
    }

    @Test
    public void shouldValidateMinimum() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"score\": {\"type\": \"integer\", \"minimum\": 0, \"maximum\": 100}}}"
        );

        AsyncApiSchemaValidator.ValidationResult valid = validator.validate("{\"score\": 50}", schema);
        assertThat(valid.isValid(), is(true));

        AsyncApiSchemaValidator.ValidationResult invalid = validator.validate("{\"score\": -1}", schema);
        assertThat(invalid.isValid(), is(false));
    }

    @Test
    public void shouldValidatePattern() throws Exception {
        JsonNode schema = MAPPER.readTree(
            "{\"type\": \"object\", \"properties\": {\"code\": {\"type\": \"string\", \"pattern\": \"^[A-Z]{3}$\"}}}"
        );

        AsyncApiSchemaValidator.ValidationResult valid = validator.validate("{\"code\": \"ABC\"}", schema);
        assertThat(valid.isValid(), is(true));

        AsyncApiSchemaValidator.ValidationResult invalid = validator.validate("{\"code\": \"abc\"}", schema);
        assertThat(invalid.isValid(), is(false));
    }

    @Test
    public void shouldCompileEachSchemaOnceWhenValidatingABatch() throws Exception {
        int[] compiles = {0};
        AsyncApiSchemaValidator counting = new AsyncApiSchemaValidator() {
            @Override
            org.mockserver.validator.jsonschema.JsonSchemaValidator compile(JsonNode schema) throws Exception {
                compiles[0]++;
                return super.compile(schema);
            }
        };
        JsonNode shared = MAPPER.readTree("{\"type\":\"object\",\"required\":[\"id\"]}");
        JsonNode other = MAPPER.readTree("{\"type\":\"object\",\"required\":[\"id\"]}");
        java.util.List<AsyncApiSchemaValidator.Request> requests = java.util.List.of(
            new AsyncApiSchemaValidator.Request("{\"id\":1}", shared),
            new AsyncApiSchemaValidator.Request("{}", other),
            new AsyncApiSchemaValidator.Request("{}", shared),
            new AsyncApiSchemaValidator.Request(" ", shared),
            new AsyncApiSchemaValidator.Request("{\"id\":2}", null),
            new AsyncApiSchemaValidator.Request("{\"id\":3}", shared));
        java.util.List<AsyncApiSchemaValidator.ValidationResult> results = counting.validateAll(requests);
        assertThat(compiles[0], is(2));
        assertThat(results.get(0).isValid(), is(true));
        assertThat(results.get(1).isValid(), is(false));
        assertThat(results.get(2).isValid(), is(false));
        assertThat(results.get(3).getErrors(), is("payload is null or blank"));
        assertThat(results.get(4).isValid(), is(true));
        assertThat(results.get(5).isValid(), is(true));
    }

    @Test
    public void shouldGiveTheSameResultsInABatchAsOneAtATime() throws Exception {
        JsonNode schema = MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"integer\",\"maximum\":5}}}");
        String[] payloads = {"{\"n\":1}", "{\"n\":9}", "not json", "{\"n\":9}", "{\"n\":\"x\"}"};
        java.util.List<AsyncApiSchemaValidator.Request> requests = new java.util.ArrayList<>();
        for (String payload : payloads) {
            requests.add(new AsyncApiSchemaValidator.Request(payload, schema));
        }
        java.util.List<AsyncApiSchemaValidator.ValidationResult> results = validator.validateAll(requests);
        for (int index = 0; index < payloads.length; index++) {
            AsyncApiSchemaValidator.ValidationResult single = validator.validate(payloads[index], schema);
            assertThat(payloads[index], results.get(index).isValid(), is(single.isValid()));
            assertThat(payloads[index], results.get(index).getErrors(), is(single.getErrors()));
        }
    }

    @Test
    public void shouldBoundTheErrorTextOfManyMessagesSharingASchemaWithALongConst() throws Exception {
        // 1,000 messages $ref one schema whose 20,000-character const every error repeats, each with its own example
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
            + "\"channels\":{\"c0\":{\"address\":\"c0\",\"messages\":{");
        for (int j = 0; j < 1_000; j++) {
            spec.append(j > 0 ? "," : "").append("\"m").append(j).append("\":{\"payload\":{\"$ref\":\"#/components/schemas/S\"},"
                + "\"examples\":[{\"payload\":\"x").append(j).append("\"}]}");
        }
        spec.append("}}},\"components\":{\"schemas\":{\"S\":{\"const\":\"").append("k".repeat(20_000)).append("\"}}}}");
        org.mockserver.async.asyncapi.AsyncApiSpec parsed = new org.mockserver.async.asyncapi.AsyncApiParser().parse(spec.toString());
        java.util.List<AsyncApiSchemaValidator.Request> requests = new java.util.ArrayList<>();
        for (org.mockserver.async.asyncapi.AsyncApiMessage message : parsed.getChannels().get(0).getMessages()) {
            requests.add(new AsyncApiSchemaValidator.Request(
                new ObjectMapper().writeValueAsString(message.getPayloadExamples().get(0)), message.getPayloadSchema()));
        }

        java.util.List<AsyncApiSchemaValidator.ValidationResult> results = validator.validateAll(requests);

        long retained = 0;
        for (AsyncApiSchemaValidator.ValidationResult result : results) {
            assertThat(result.isValid(), is(false));
            assertThat(result.getErrors().length(), lessThanOrEqualTo(AsyncApiSchemaValidator.MAX_ERRORS_LENGTH + 20));
            retained += result.getErrors().length();
        }
        // each error shows the const shortened, never its 20,000 characters
        assertThat(results.get(0).getErrors(), endsWith("..., found \"x0\""));
        assertThat(results.get(0).getErrors().length(), lessThan(200));
        assertThat(retained, lessThan(AsyncApiSchemaValidator.MAX_ERRORS_CHARACTERS + 1_000 * 20L));
    }

    @Test
    public void shouldKeepOnlyTheLengthOfLaterErrorsOnceABatchHasKeptItsCharacterLimit() throws Exception {
        // 30 long keys whose values fail a long pattern: each report is about 5,900 characters, over MAX_ERRORS_LENGTH
        JsonNode schema = MAPPER.readTree("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\",\"pattern\":\"^"
            + "k".repeat(100) + "$\"}}");
        java.util.List<AsyncApiSchemaValidator.Request> requests = new java.util.ArrayList<>();
        for (int j = 0; j < 400; j++) {
            StringBuilder payload = new StringBuilder("{");
            for (int key = 0; key < 30; key++) {
                payload.append(key > 0 ? "," : "").append('"').append(key).append("k".repeat(100)).append("\":\"x").append(j).append('"');
            }
            requests.add(new AsyncApiSchemaValidator.Request(payload.append('}').toString(), schema));
        }

        java.util.List<AsyncApiSchemaValidator.ValidationResult> results = validator.validateAll(requests);

        long retained = 0;
        for (AsyncApiSchemaValidator.ValidationResult result : results) {
            assertThat(result.isValid(), is(false));
            assertThat(result.getErrors().length(), lessThanOrEqualTo(AsyncApiSchemaValidator.MAX_ERRORS_LENGTH + 20));
            retained += result.getErrors().length();
        }
        // the first results keep their cut errors, the last only "...(<N> chars)"
        assertThat(results.get(0).getErrors(), startsWith("30 errors:"));
        assertThat(results.get(0).getErrors(), endsWith(" chars)"));
        assertThat(results.get(results.size() - 1).getErrors(), matchesPattern("\\.\\.\\.\\(\\d+ chars\\)"));
        assertThat(retained, lessThan(AsyncApiSchemaValidator.MAX_ERRORS_CHARACTERS + 400 * 20L));
    }
}
