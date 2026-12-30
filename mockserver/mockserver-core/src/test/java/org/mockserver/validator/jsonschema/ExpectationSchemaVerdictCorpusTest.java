package org.mockserver.validator.jsonschema;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

/**
 * Checks every document in {@code expectation-schema-verdicts.tsv} against MockServer's own schemas. Each line holds
 * the verdict and error count the validator gave before closest-alternative reporting, recorded from that release's
 * code, then the schema and the document. Choosing which problems to report must never change whether a document is
 * valid, and must never report more errors than were reported before.
 */
public class ExpectationSchemaVerdictCorpusTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(ExpectationSchemaVerdictCorpusTest.class);
    private static final Map<String, JsonSchemaValidator> VALIDATORS = Map.of(
        "expectation", JsonSchemaExpectationValidator.jsonSchemaExpectationValidator(LOGGER),
        "requestDefinition", JsonSchemaRequestDefinitionValidator.jsonSchemaRequestDefinitionValidator(LOGGER),
        "httpRequest", JsonSchemaHttpRequestValidator.jsonSchemaHttpRequestValidator(LOGGER),
        "verification", JsonSchemaVerificationValidator.jsonSchemaVerificationValidator(LOGGER),
        "verificationSequence", JsonSchemaVerificationSequenceValidator.jsonSchemaVerificationSequenceValidator(LOGGER),
        "httpResponse", JsonSchemaHttpResponseValidator.jsonSchemaHttpResponseValidator(LOGGER),
        "openAPIExpectation", JsonSchemaOpenAPIExpectationValidator.jsonSchemaOpenAPIExpectationValidator(LOGGER)
    );

    @Test
    public void shouldGiveTheRecordedVerdictAndNoMoreErrorsForEveryDocument() throws IOException {
        List<String> differences = new ArrayList<>();
        int invalid = 0;
        int checked = 0;
        for (String line : corpus()) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] fields = line.split("\t", 4);
            boolean recordedValid = "VALID".equals(fields[0]);
            long recordedErrors = Long.parseLong(fields[1]);
            String text = VALIDATORS.get(fields[2]).isValid(fields[3], false);
            checked++;
            if (text.isEmpty() != recordedValid) {
                differences.add((recordedValid ? "now invalid: " : "now valid: ") + fields[2] + " " + fields[3]);
            } else if (!recordedValid) {
                invalid++;
                long errors = Long.parseLong(text.substring(0, text.indexOf(' ')));
                if (errors > recordedErrors) {
                    differences.add(errors + " errors, recorded " + recordedErrors + ": " + fields[2] + " " + fields[3]);
                }
            }
        }
        assertThat(differences, is(empty()));
        assertThat(checked, greaterThan(1500));
        assertThat(invalid, greaterThan(1200));
    }

    private static List<String> corpus() throws IOException {
        try (InputStream corpus = ExpectationSchemaVerdictCorpusTest.class.getResourceAsStream("expectation-schema-verdicts.tsv")) {
            if (corpus == null) {
                throw new IllegalStateException("expectation-schema-verdicts.tsv not found");
            }
            return List.of(new String(corpus.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        }
    }
}
