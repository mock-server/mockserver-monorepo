package org.mockserver.async.controlplane;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Test;
import org.mockserver.async.MessageExampleGenerator;
import org.mockserver.async.asyncapi.AsyncApiParser;
import org.mockserver.async.asyncapi.AsyncApiSpec;
import org.mockserver.async.validation.AsyncApiSchemaValidator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Many messages that reach one large definition cost the parse and the load about one definition's worth of work,
 * not one per message, and a document that really needs a definition's worth per message is refused by a named limit.
 */
public class AsyncApiSharedSchemaCostTest {

    private static final int CHANNELS = 50;
    private static final int MESSAGES_PER_CHANNEL = 100;

    private final AsyncApiControlPlaneImpl controlPlane = new AsyncApiControlPlaneImpl();

    @After
    public void tearDown() {
        controlPlane.reset();
    }

    /** {@code CHANNELS x MESSAGES_PER_CHANNEL} messages, each with the given payload, and a component of the given width. */
    private static String spec(String payload, int width, boolean withDefault) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int c = 0; c < CHANNELS; c++) {
            spec.append(c > 0 ? "," : "").append("\"c").append(c).append("\":{\"address\":\"c").append(c).append("\",\"messages\":{");
            for (int m = 0; m < MESSAGES_PER_CHANNEL; m++) {
                spec.append(m > 0 ? "," : "").append("\"m").append(m).append("\":{\"payload\":").append(payload).append('}');
            }
            spec.append("}}");
        }
        spec.append("},\"components\":{\"schemas\":{\"Big\":{\"type\":\"object\",").append(withDefault ? "\"default\":{}," : "")
            .append("\"properties\":{");
        for (int i = 0; i < width; i++) {
            spec.append(i > 0 ? "," : "").append("\"p").append(i).append("\":{\"type\":\"boolean\"}");
        }
        return spec.append("}}}}}").toString();
    }

    // compiling this component once per message, rather than once, takes far longer than the timeout
    @Test(timeout = 20_000)
    public void shouldLoadManyMessagesSharingOneReferenceToALargeComponent() {
        JsonNode response = controlPlane.load(spec("{\"$ref\":\"#/components/schemas/Big\"}", 20_000, true));
        assertThat(response.get("loaded").asBoolean(), is(true));
        assertThat(response.get("channelCount").asInt(), is(CHANNELS));
    }

    @Test(timeout = 30_000)
    public void shouldParseManyMessagesWrappingASmallComponentInPayloadsOfTheirOwn() throws Exception {
        AsyncApiSpec spec = new AsyncApiParser().parse(spec("{\"properties\":{\"w\":{\"$ref\":\"#/components/schemas/Big\"}}}", 10, false));
        assertThat(spec.getChannels(), hasSize(CHANNELS));
        assertThat(spec.getChannels().get(0).getMessages().get(0).getPayloadSchema().at("/components/schemas/Big").isObject(), is(true));
    }

    @Test(timeout = 30_000)
    public void shouldRefuseManyMessagesWrappingALargeComponentInPayloadsOfTheirOwn() {
        String document = spec("{\"properties\":{\"w\":{\"$ref\":\"#/components/schemas/Big\"}}}", 2_000, false);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new AsyncApiParser().parse(document));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_REFERENCED_SCHEMA_SIZE"));
    }

    @Test(timeout = 30_000)
    public void shouldRefuseManyMessagesWrappingALongStringInPayloadsOfTheirOwn() {
        // the component is a few values, but its description counts again for every payload it is grafted into
        String document = spec("{\"properties\":{\"w\":{\"$ref\":\"#/components/schemas/Big\"}}}", 1, false)
            .replace("\"Big\":{\"type\":\"object\",", "\"Big\":{\"type\":\"object\",\"description\":\"" + "d".repeat(5_000) + "\",");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new AsyncApiParser().parse(document));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_REFERENCED_SCHEMA_SIZE"));
    }

    /** {@code CHANNELS x MESSAGES_PER_CHANNEL} messages that all {@code $ref} one message with one large explicit example. */
    private static String specSharingOneExample() {
        return specSharingOneExample(1_000);
    }

    private static String specSharingOneExample(int exampleLength) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int c = 0; c < CHANNELS; c++) {
            spec.append(c > 0 ? "," : "").append("\"c").append(c).append("\":{\"address\":\"c").append(c).append("\",\"messages\":{");
            for (int m = 0; m < MESSAGES_PER_CHANNEL; m++) {
                spec.append(m > 0 ? "," : "").append("\"m").append(m).append("\":{\"$ref\":\"#/components/messages/M\"}");
            }
            spec.append("}}");
        }
        return spec.append("},\"components\":{\"messages\":{\"M\":{\"payload\":{\"type\":\"object\"},")
            .append("\"examples\":[{\"payload\":{\"s\":\"").append("x".repeat(exampleLength)).append("\"}}]}}}}").toString();
    }

    @Test(timeout = 30_000)
    public void shouldBuildOneCopyOfAnExampleSharedByManyMessages() throws Exception {
        Map<?, String> examples = new MessageExampleGenerator().generateMessageExamples(new AsyncApiParser().parse(specSharingOneExample()));
        assertThat(examples.size(), is(CHANNELS * MESSAGES_PER_CHANNEL));
        Set<String> copies = Collections.newSetFromMap(new IdentityHashMap<>());
        copies.addAll(examples.values());
        assertThat(copies, hasSize(1));
    }

    @Test(timeout = 30_000)
    public void shouldValidateOneCopyOfAnExampleSharedByManyMessagesWhenLoading() {
        List<String> checked = new ArrayList<>();
        AsyncApiControlPlaneImpl recording = AsyncApiControlPlaneImpl.withSchemaValidator(new AsyncApiSchemaValidator() {
            @Override
            public List<ValidationResult> validateAll(List<Request> requests) {
                requests.forEach(request -> checked.add(request.getPayload()));
                return super.validateAll(requests);
            }
        });
        try {
            JsonNode response = recording.load(specSharingOneExample());
            assertThat(response.get("loaded").asBoolean(), is(true));
            assertThat(response.has("validationIssues"), is(false));
        } finally {
            recording.reset();
        }
        // each channel's first message as published, and each message's first explicit example
        assertThat(checked, hasSize(CHANNELS + CHANNELS * MESSAGES_PER_CHANNEL));
        Set<String> copies = Collections.newSetFromMap(new IdentityHashMap<>());
        copies.addAll(checked);
        assertThat(copies, hasSize(1));
    }

    @Test(timeout = 30_000)
    public void shouldRefuseManyMessagesSharingAnExampleTooLargeToPublishForEach() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> controlPlane.load(specSharingOneExample(300_000)));
        assertThat(e.getMessage(), containsString("MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS"));
    }

    @Test(timeout = 30_000)
    public void shouldRefuseHttpExpectationsForManyChannelsSharingALargeExample() {
        // one message per channel, so the expectation generator returns the example once per channel
        String document = specSharingOneExample(300_000).replaceAll(",\"m[1-9][0-9]*\":\\{\"\\$ref\":\"#/components/messages/M\"}", "");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> new AsyncApiHttpExpectationGenerator().generateSerialized(document));
        assertThat(e.getMessage(), containsString("MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS"));
    }

    // compiling this 2,500,000-character schema once per message, rather than once, takes far longer than the timeout
    @Test(timeout = 30_000)
    public void shouldLoadManyMessagesWithTheirOwnExamplesSharingOneVeryLargeSchema() {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int c = 0; c < CHANNELS; c++) {
            spec.append(c > 0 ? "," : "").append("\"c").append(c).append("\":{\"address\":\"c").append(c).append("\",\"messages\":{");
            for (int m = 0; m < MESSAGES_PER_CHANNEL; m++) {
                spec.append(m > 0 ? "," : "").append("\"m").append(m).append("\":{\"payload\":{\"$ref\":\"#/components/schemas/Big\"},")
                    .append("\"examples\":[{\"payload\":{\"n\":").append(c * MESSAGES_PER_CHANNEL + m).append("}}]}");
            }
            spec.append("}}");
        }
        spec.append("},\"components\":{\"schemas\":{\"Big\":{\"type\":\"object\",\"description\":\"")
            .append("d".repeat(2_500_000)).append("\"}}}}");
        JsonNode response = controlPlane.load(spec.toString());
        assertThat(response.get("loaded").asBoolean(), is(true));
        assertThat(response.has("validationIssues"), is(false));
    }
}
