package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.ERRORS_NOT_REPORTED;

/**
 * {@link JsonSchemaValidator#isValidWithoutReport} is empty exactly when {@link JsonSchemaValidator#isValid(String,
 * boolean)} is, across the {@link CappedErrorsExecutionContextTest} corpus and inputs with many failing items.
 */
public class JsonSchemaValidatorWithoutReportTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final MockServerLogger LOGGER = new MockServerLogger();

    @Test
    public void shouldPassOrFailTheSameWayAsTheReport() throws Exception {
        List<JsonNode> inputs = CappedErrorsExecutionContextTest.inputs();
        int compared = 0;
        int failing = 0;
        for (String[] schemaAndDialect : CappedErrorsExecutionContextTest.SCHEMAS) {
            JsonSchemaValidator validator = new JsonSchemaValidator(LOGGER, schemaAndDialect[1]);
            for (JsonNode input : inputs) {
                failing += compare(validator, schemaAndDialect[1], OBJECT_MAPPER.writeValueAsString(input)) ? 0 : 1;
                compared++;
            }
            compare(validator, schemaAndDialect[1], manyItems(40_000));
            compare(validator, schemaAndDialect[1], "not json");
        }
        assertThat(compared, greaterThan(CappedErrorsExecutionContextTest.SCHEMAS.length * 50));
        assertThat(failing, greaterThan(CappedErrorsExecutionContextTest.SCHEMAS.length * 10));
    }

    private static boolean compare(JsonSchemaValidator validator, String schema, String json) {
        String report = validator.isValid(json, false);
        String withoutReport = validator.isValidWithoutReport(json);
        String description = "schema " + schema + " input " + (json.length() > 300 ? json.substring(0, 300) + "..." : json);
        assertThat(description, withoutReport.isEmpty(), is(report.isEmpty()));
        if (report.matches("(?s)\\d+ errors?:.*")) {
            assertThat(description, withoutReport, is(ERRORS_NOT_REPORTED));
        }
        return report.isEmpty();
    }

    private static String manyItems(int items) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < items; i++) {
            json.append(i == 0 ? "" : ",").append(i % 2 == 0 ? "1" : "\"a\"");
        }
        return json.append(']').toString();
    }
}
