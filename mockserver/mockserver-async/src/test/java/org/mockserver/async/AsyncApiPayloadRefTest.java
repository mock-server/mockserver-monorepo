package org.mockserver.async;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.async.asyncapi.AsyncApiChannel;
import org.mockserver.async.asyncapi.AsyncApiMessage;
import org.mockserver.async.asyncapi.AsyncApiParser;
import org.mockserver.async.asyncapi.AsyncApiSpec;
import org.mockserver.async.validation.AsyncApiSchemaValidator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * A payload given as {@code $ref} to {@code components/schemas}, the most common AsyncAPI payload shape, must give a
 * published example built from the referenced schema (not {@code {}}), and that example must validate against it,
 * including through nested property references.
 */
public class AsyncApiPayloadRefTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // components.schemas, indented to sit under a top-level components key
    private static final String SCHEMAS = "  schemas:\n"
        + "    Order:\n"
        + "      type: object\n"
        + "      required: [orderId, customer, lines]\n"
        + "      properties:\n"
        + "        orderId: { type: integer, minimum: 1 }\n"
        + "        customer: { $ref: '#/components/schemas/Customer' }\n"
        + "        lines:\n"
        + "          type: array\n"
        + "          minItems: 1\n"
        + "          items: { $ref: '#/components/schemas/Line' }\n"
        + "    Customer:\n"
        + "      type: object\n"
        + "      required: [email]\n"
        + "      properties:\n"
        + "        email: { type: string, format: email }\n"
        + "    Line:\n"
        + "      type: object\n"
        + "      required: [sku]\n"
        + "      properties:\n"
        + "        sku: { type: string, minLength: 3, maxLength: 3 }\n";

    private final AsyncApiParser parser = new AsyncApiParser();
    private final MessageExampleGenerator generator = new MessageExampleGenerator();
    private final AsyncApiSchemaValidator validator = new AsyncApiSchemaValidator();

    private void assertOrderExample(AsyncApiMessage message) throws Exception {
        String example = generator.generateExample(message);
        JsonNode node = MAPPER.readTree(example);
        assertThat(example, node.get("orderId").asInt(), is(1));
        assertThat(example, node.get("customer").get("email").asText(), is("user@example.com"));
        assertThat(example, node.get("lines").size(), is(1));
        assertThat(example, node.get("lines").get(0).get("sku").asText(), is("str"));
        AsyncApiSchemaValidator.ValidationResult result = validator.validate(example, message.getPayloadSchema());
        assertThat(String.valueOf(result.getErrors()), result.isValid(), is(true));
        // and an example missing the referenced required property is rejected, so the reference really is resolved
        assertThat(validator.validate("{\"orderId\":1,\"customer\":{},\"lines\":[]}", message.getPayloadSchema()).isValid(), is(false));
    }

    @Test
    public void shouldGenerateAConformingExampleFromAV3PayloadRef() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 3.0.0\n"
            + "info: { title: Orders, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    messages:\n"
            + "      orderPlaced:\n"
            + "        payload: { $ref: '#/components/schemas/Order' }\n"
            + "components:\n" + SCHEMAS);
        assertOrderExample(spec.getChannels().get(0).getMessages().get(0));
    }

    @Test
    public void shouldGenerateAConformingExampleFromAV2MessageRefToAPayloadRef() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 2.6.0\n"
            + "info: { title: Orders, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    publish:\n"
            + "      message: { $ref: '#/components/messages/OrderPlaced' }\n"
            + "components:\n"
            + "  messages:\n"
            + "    OrderPlaced:\n"
            + "      payload: { $ref: '#/components/schemas/Order' }\n"
            + SCHEMAS);
        AsyncApiChannel channel = spec.getChannels().get(0);
        assertThat(channel.getPayloadSchema(), is(notNullValue()));
        assertOrderExample(channel.getMessages().get(0));
        assertThat(MAPPER.readTree(generator.generateExample(channel)).get("orderId").asInt(), is(1));
    }

    @Test
    public void shouldUseTheExampleOfAReferencedV2Payload() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 2.6.0\n"
            + "info: { title: Orders, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    publish:\n"
            + "      message:\n"
            + "        payload: { $ref: '#/components/schemas/Order' }\n"
            + "components:\n"
            + "  schemas:\n"
            + "    Order:\n"
            + "      type: object\n"
            + "      properties: { orderId: { type: integer } }\n"
            + "      example: { orderId: 42 }\n");
        assertThat(generator.generateExample(spec.getChannels().get(0)), is("{\"orderId\":42}"));
    }

    @Test
    public void shouldLeaveASchemaWithoutReferencesUnchanged() throws Exception {
        String document = "{\"asyncapi\":\"3.0.0\",\"channels\":{\"c\":{\"messages\":{\"m\":{\"payload\":"
            + "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}}}}}}}}";
        JsonNode payload = MAPPER.readTree(document).get("channels").get("c").get("messages").get("m").get("payload");
        assertThat(parser.parse(document).getChannels().get(0).getPayloadSchema(), is(payload));
    }
}
