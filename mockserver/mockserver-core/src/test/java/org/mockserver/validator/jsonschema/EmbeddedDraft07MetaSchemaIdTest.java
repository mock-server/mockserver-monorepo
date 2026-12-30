package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

/**
 * The assembled schemas embed the draft-07 meta-schema as {@code #/definitions/draft-07}. That copy must not keep
 * the official {@code http://json-schema.org/draft-07/schema#} {@code $id}: Ajv 8 already registers that id, so it
 * rejects the whole document (served as {@code mockserver://schema/expectation} and published on the website) with
 * "resolves to more than one schema". The copy still needs an absolute {@code $id} of its own, so that {@code "#"}
 * inside it keeps meaning the meta-schema rather than the document that embeds it.
 */
public class EmbeddedDraft07MetaSchemaIdTest {

    private static final MockServerLogger LOGGER = new MockServerLogger();

    private static Map<String, JsonSchemaValidator> assembledSchemas() {
        Map<String, JsonSchemaValidator> validators = new LinkedHashMap<>();
        validators.put("expectation", JsonSchemaExpectationValidator.jsonSchemaExpectationValidator(LOGGER));
        validators.put("httpRequest", JsonSchemaHttpRequestValidator.jsonSchemaHttpRequestValidator(LOGGER));
        validators.put("httpResponse", JsonSchemaHttpResponseValidator.jsonSchemaHttpResponseValidator(LOGGER));
        validators.put("requestDefinition", JsonSchemaRequestDefinitionValidator.jsonSchemaRequestDefinitionValidator(LOGGER));
        validators.put("verification", JsonSchemaVerificationValidator.jsonSchemaVerificationValidator(LOGGER));
        validators.put("verificationSequence", JsonSchemaVerificationSequenceValidator.jsonSchemaVerificationSequenceValidator(LOGGER));
        validators.put("httpRequestAndHttpResponse", JsonSchemaHttpRequestAndHttpResponseValidator.jsonSchemaHttpRequestAndHttpResponseValidator(LOGGER));
        return validators;
    }

    @Test
    public void shouldNotEmbedASchemaUnderAJsonSchemaOrgMetaSchemaId() throws Exception {
        List<String> offending = new ArrayList<>();
        for (Map.Entry<String, JsonSchemaValidator> entry : assembledSchemas().entrySet()) {
            JsonNode schema = ObjectMapperFactory.createObjectMapper().readTree(entry.getValue().getSchema());
            collectMetaSchemaIds(entry.getKey(), "#", schema, offending);
        }
        assertThat(offending, is(empty()));
    }

    @Test
    public void shouldGiveTheEmbeddedMetaSchemaItsOwnAbsoluteId() throws Exception {
        JsonNode schema = ObjectMapperFactory.createObjectMapper()
            .readTree(JsonSchemaExpectationValidator.jsonSchemaExpectationValidator(LOGGER).getSchema());
        assertThat(schema.at("/definitions/draft-07/$id").asText(), is("urn:mockserver:schema:draft-07"));
    }

    @Test
    public void shouldStillValidateNestedSchemasAgainstTheEmbeddedMetaSchema() {
        // "#" inside the embedded copy must resolve to the meta-schema, not to the expectation schema around it
        String result = JsonSchemaExpectationValidator.jsonSchemaExpectationValidator(LOGGER).isValid(
            "{ \"httpRequest\" : { \"path\" : { \"schema\" : { \"allOf\" : [ { \"type\" : 12 } ] } } }, \"httpResponse\" : { } }"
        );
        assertThat(result, containsString("$.httpRequest.path.schema.allOf[0].type: expected one of \"array\", \"boolean\", \"integer\", \"null\", \"number\", \"object\", \"string\", found 12"));
    }

    private static void collectMetaSchemaIds(String schemaName, String pointer, JsonNode node, List<String> offending) {
        if (node.isObject()) {
            JsonNode id = node.get("$id");
            if (id != null && id.isTextual() && id.asText().matches("(?i)https?://json-schema\\.org/.*")) {
                offending.add(schemaName + " " + pointer + "/$id = " + id.asText());
            }
            node.properties().forEach(entry -> collectMetaSchemaIds(schemaName, pointer + "/" + entry.getKey(), entry.getValue(), offending));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectMetaSchemaIds(schemaName, pointer + "/" + i, node.get(i), offending);
            }
        }
    }
}
