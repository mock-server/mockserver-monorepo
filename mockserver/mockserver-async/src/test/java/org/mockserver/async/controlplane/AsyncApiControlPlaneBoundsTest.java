package org.mockserver.async.controlplane;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Test;
import org.mockserver.async.subscribe.MessageSubscriber;
import org.mockserver.async.subscribe.RecordedMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Load-time bounds of {@link AsyncApiControlPlaneImpl}: every published message's example is validated, a schema too
 * large to synthesize from is refused before any broker connects, and the publish interval has a floor.
 */
public class AsyncApiControlPlaneBoundsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AsyncApiControlPlaneImpl controlPlane = new AsyncApiControlPlaneImpl();

    @After
    public void tearDown() {
        controlPlane.reset();
    }

    private static List<String> issueContexts(JsonNode response) {
        List<String> contexts = new ArrayList<>();
        JsonNode issues = response.get("validationIssues");
        if (issues != null) {
            issues.forEach(issue -> contexts.add(issue.get("channel").asText() + "/" + issue.get("context").asText()));
        }
        return contexts;
    }

    @Test
    public void shouldValidateTheGeneratedExampleOfEveryMessageNotJustTheFirst() {
        // the second message has no example, and the example synthesized for its pattern cannot satisfy it
        JsonNode response = controlPlane.load("asyncapi: 3.0.0\n"
            + "info: { title: Two messages, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    messages:\n"
            + "      created:\n"
            + "        payload: { type: object, properties: { id: { type: string } } }\n"
            + "      coded:\n"
            + "        payload: { type: object, required: [code], properties: { code: { type: string, pattern: '^[0-9]{3}$' } } }\n");

        assertThat(issueContexts(response), contains("orders/generated_example:coded"));
    }

    @Test
    public void shouldNameAnUnnamedLaterMessageByItsPosition() {
        JsonNode response = controlPlane.load("asyncapi: 2.6.0\n"
            + "info: { title: One of, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    publish:\n"
            + "      message:\n"
            + "        oneOf:\n"
            + "          - payload: { type: integer }\n"
            + "          - payload: { type: string, pattern: '^[0-9]{3}$' }\n");

        assertThat(issueContexts(response), contains("orders/generated_example:message[1]"));
    }

    @Test
    public void shouldReportAnInvalidExplicitExampleOfALaterMessageOnce() {
        JsonNode response = controlPlane.load("asyncapi: 3.0.0\n"
            + "info: { title: Explicit, version: 1.0.0 }\n"
            + "channels:\n"
            + "  events:\n"
            + "    messages:\n"
            + "      good:\n"
            + "        payload: { type: object, properties: { count: { type: integer } } }\n"
            + "      bad:\n"
            + "        payload: { type: object, properties: { count: { type: integer } } }\n"
            + "        examples:\n"
            + "          - payload: { count: not-a-number }\n");

        assertThat(issueContexts(response), contains("events/first_message_example:bad"));
    }

    @Test
    public void shouldKeepTheChannelLevelContextForTheFirstMessage() {
        JsonNode response = controlPlane.load("asyncapi: 2.6.0\n"
            + "info: { title: One, version: 1.0.0 }\n"
            + "channels:\n"
            + "  codes:\n"
            + "    publish:\n"
            + "      message:\n"
            + "        payload: { type: string, pattern: '^[0-9]{3}$' }\n");

        assertThat(issueContexts(response), contains("codes/generated_example"));
    }

    @Test
    public void shouldRefuseASchemaTooLargeToSynthesizeBeforeConnectingAnyBroker() throws Exception {
        String body = MAPPER.writeValueAsString(MAPPER.createObjectNode()
            .put("spec", "asyncapi: 2.6.0\n"
                + "info: { title: Big, version: 1.0.0 }\n"
                + "channels:\n"
                + "  big:\n"
                + "    publish:\n"
                + "      message:\n"
                + "        payload: { type: array, minItems: 100000000, items: { type: integer } }\n")
            .set("brokerConfig", MAPPER.createObjectNode().put("kafkaBootstrapServers", "127.0.0.1:1")));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> controlPlane.load(body));

        assertThat(e.getMessage(), allOf(containsString("channel 'big'"), containsString("MAX_SYNTHESIZED_ARRAY_ITEMS")));
        assertThat(controlPlane.status().get("loaded").asBoolean(), is(false));
        assertThat(controlPlane.status().get("publishers").asInt(), is(0));
    }

    @Test
    public void shouldRefuseAPublishIntervalBelowTheFloor() throws Exception {
        for (long interval : new long[]{1, AsyncApiControlPlaneImpl.MIN_PUBLISH_INTERVAL_MILLIS - 1, -1}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> controlPlane.parseBrokerConfig(MAPPER.readTree("{\"publishIntervalMillis\": " + interval + "}")));
            assertThat(e.getMessage(), allOf(containsString("publishIntervalMillis"),
                containsString("MIN_PUBLISH_INTERVAL_MILLIS")));
        }
    }

    @Test
    public void shouldAcceptNoScheduleOrAnIntervalAtTheFloor() throws Exception {
        assertThat(controlPlane.parseBrokerConfig(MAPPER.readTree("{\"publishIntervalMillis\": 0}")).publishIntervalMillis, is(0L));
        assertThat(controlPlane.parseBrokerConfig(MAPPER.readTree("{\"publishIntervalMillis\": "
            + AsyncApiControlPlaneImpl.MIN_PUBLISH_INTERVAL_MILLIS + "}")).publishIntervalMillis,
            is(AsyncApiControlPlaneImpl.MIN_PUBLISH_INTERVAL_MILLIS));
    }

    @Test
    public void shouldRefuseAPublishIntervalBelowTheFloorOnLoad() throws Exception {
        String body = "{\"spec\": {\"asyncapi\": \"2.6.0\", \"channels\": {}}, \"brokerConfig\": {\"publishIntervalMillis\": 1}}";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> controlPlane.load(body));
        assertThat(e.getMessage(), containsString("publishIntervalMillis"));
    }

    /** A JSON array of {@code items} numbers, each of which fails a schema asking for strings. */
    private static String numbers(int items) {
        return "[" + String.join(",", Collections.nCopies(items, "1")) + "]";
    }

    /** Items of an array schema that a number fails, with ten 101-character allowed values each error lists. */
    private static final String LONG_ENUM_ITEMS = longEnumItems();

    private static String longEnumItems() {
        StringBuilder items = new StringBuilder("{\"enum\":[");
        for (int value = 0; value < 10; value++) {
            items.append(value > 0 ? "," : "").append('"').append(value).append("k".repeat(100)).append('"');
        }
        return items.append("]}").toString();
    }

    /** {@code messages} messages on channel c0 that all {@code $ref} one message whose example fails its schema. */
    private static String specWithFailingSharedExample(int messages, int items) {
        return specWithFailingSharedExample(messages, items, "{\"type\":\"string\"}");
    }

    /** As above, with {@code itemSchema} as the schema of each item of the message's array payload. */
    private static String specWithFailingSharedExample(int messages, int items, String itemSchema) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
            + "\"channels\":{\"c0\":{\"address\":\"c0\",\"messages\":{");
        for (int m = 0; m < messages; m++) {
            spec.append(m > 0 ? "," : "").append("\"m").append(m).append("\":{\"$ref\":\"#/components/messages/M\"}");
        }
        return spec.append("}}},\"components\":{\"messages\":{\"M\":{\"payload\":{\"type\":\"array\",\"items\":").append(itemSchema).append("},")
            .append("\"examples\":[{\"payload\":").append(numbers(items)).append("}]}}}}").toString();
    }

    private static void assertErrorsListedWithinTheDisplayCap(JsonNode errors) {
        assertThat(errors.asText().length(), lessThanOrEqualTo(AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_LENGTH + 20));
        // the report lists the first errors and counts the rest, so it stays within the limit before any cut
        assertThat(errors.asText(), endsWith(" more errors not shown"));
    }

    @Test(timeout = 30_000)
    public void shouldKeepTheLoadResponseSmallWhenManyMessagesShareAnExampleWithManyErrors() throws Exception {
        JsonNode response = controlPlane.load(specWithFailingSharedExample(1_000, 1_000));

        assertThat(MAPPER.writeValueAsString(response).length(), lessThan(1_500_000));
        assertThat(response.get("validationIssues").size(), greaterThan(0));
        response.get("validationIssues").forEach(issue -> assertErrorsListedWithinTheDisplayCap(issue.get("errors")));
    }

    @Test(timeout = 30_000)
    public void shouldKeepTheStatusResponseSmallWhenManyRecordedMessagesHaveManyErrors() throws Exception {
        // each recorded message's report is about 22,000 characters, so it is cut, and 1,000 of them pass the budget
        controlPlane.load(specWithFailingSharedExample(1_000, 1_000, LONG_ENUM_ITEMS));
        List<RecordedMessage> recorded = new ArrayList<>();
        String payload = numbers(100);
        for (int i = 0; i < 1_000; i++) {
            recorded.add(new RecordedMessage("c0", null, payload, Collections.emptyMap()));
        }
        controlPlane.addSubscriberForTesting(new MessageSubscriber() {
            public void subscribe(String channel) {
            }

            public void unsubscribe(String channel) {
            }

            public List<RecordedMessage> getRecordedMessages(String channel) {
                return recorded;
            }

            public List<RecordedMessage> getAllRecordedMessages() {
                return recorded;
            }

            public void close() {
            }
        });

        JsonNode status = controlPlane.status();

        JsonNode first = status.get("recordedMessages").get(0);
        assertThat(first.get("schemaValid").asBoolean(), is(false));
        assertThat(first.get("schemaErrors").asText().length(), lessThanOrEqualTo(AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_LENGTH + 20));
        assertThat(first.get("schemaErrors").asText(), endsWith(" chars)"));
        // once the recorded messages hold MAX_VALIDATION_ERRORS_CHARACTERS of errors, later ones keep only their length
        JsonNode messages = status.get("recordedMessages");
        assertThat(messages.get(messages.size() - 1).get("schemaErrors").asText(), matchesPattern("\\.\\.\\.\\(\\d+ chars\\)"));
        long errorCharacters = 0;
        for (JsonNode message : messages) {
            errorCharacters += message.get("schemaErrors").asText().length();
        }
        assertThat(errorCharacters, lessThanOrEqualTo(AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_CHARACTERS + 1_000 * 20L));
        // 200,000 characters of recorded payloads, and at most 1,000,000 each of issue and recorded-message errors
        assertThat(MAPPER.writeValueAsString(status).length(), lessThan(2_500_000));
    }

    private static final String SHARED_MESSAGE = "{\"payload\":{\"type\":\"string\"},\"examples\":[{\"payload\":1}]";

    /** A v2 channel whose {@code oneOf} has {@code entries} {@code $ref}s to one message with a long name and a failing example. */
    private static String v2SpecSharingALongNamedMessage(int entries, int nameLength) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"2.6.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
            + "\"channels\":{\"c0\":{\"publish\":{\"message\":{\"oneOf\":[");
        for (int j = 0; j < entries; j++) {
            spec.append(j > 0 ? "," : "").append("{\"$ref\":\"#/components/messages/M\"}");
        }
        return spec.append("]}}}},\"components\":{\"messages\":{\"M\":").append(SHARED_MESSAGE)
            .append(",\"name\":\"").append("n".repeat(nameLength)).append("\"}}}}").toString();
    }

    /** A v3 channel with a long key and {@code messages} messages that {@code $ref} one message with a failing example. */
    static String v3SpecWithALongChannelName(int messages, int nameLength) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
            + "\"channels\":{\"").append("n".repeat(nameLength)).append("\":{\"address\":\"c0\",\"messages\":{");
        for (int j = 0; j < messages; j++) {
            spec.append(j > 0 ? "," : "").append("\"m").append(j).append("\":{\"$ref\":\"#/components/messages/M\"}");
        }
        return spec.append("}}},\"components\":{\"messages\":{\"M\":").append(SHARED_MESSAGE).append("}}}}").toString();
    }

    private void assertLoadAndStatusStaySmall(String spec) throws Exception {
        JsonNode response = controlPlane.load(spec);
        assertThat(response.get("validationIssues").size(), greaterThan(100));
        // each of the issues names its channel and message, cut to ReportedText.MAX_NAME_LENGTH
        assertThat(MAPPER.writeValueAsString(response).length(), lessThan(600_000));
        assertThat(MAPPER.writeValueAsString(controlPlane.status()).length(), lessThan(600_000));
    }

    @Test(timeout = 30_000)
    public void shouldKeepTheResponsesSmallWhenManyOneOfEntriesShareALongNamedMessage() throws Exception {
        assertLoadAndStatusStaySmall(v2SpecSharingALongNamedMessage(1_000, 20_000));
        // the name is cut where the context is built, so the issue still reports the name's own length
        String context = controlPlane.status().get("validationIssues").get(0).get("context").asText();
        assertThat(context, startsWith("first_message_example:nnn"));
        assertThat(context, endsWith("...(20000 chars)"));
    }

    @Test(timeout = 30_000)
    public void shouldKeepTheResponsesSmallWhenManyMessagesShareALongChannelName() throws Exception {
        assertLoadAndStatusStaySmall(v3SpecWithALongChannelName(1_000, 20_000));
    }

    @Test(timeout = 30_000)
    public void shouldCountTheNamesOfIssuesTowardTheirTextLimit() {
        // each issue carries the long channel name and about 1,000 characters of errors
        String spec = v3SpecWithALongChannelName(1_000, 20_000).replace(SHARED_MESSAGE,
            "{\"payload\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"examples\":[{\"payload\":" + numbers(100) + "}]");
        JsonNode issues = controlPlane.load(spec).get("validationIssues");

        long characters = 0;
        for (JsonNode issue : issues) {
            characters += issue.get("channel").asText().length() + issue.get("context").asText().length() + issue.get("errors").asText().length();
        }
        assertThat(characters, lessThanOrEqualTo((long) AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_CHARACTERS));
        assertThat(characters, greaterThan(AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_CHARACTERS - 10_000L));
    }

    @Test(timeout = 30_000)
    public void shouldCutTheChannelNameOfEachRecordedMessage() throws Exception {
        String channel = "n".repeat(20_000);
        controlPlane.load(v3SpecWithALongChannelName(1, 20_000));
        List<RecordedMessage> recorded = Collections.nCopies(1_000, new RecordedMessage(channel, null, "\"a\"", Collections.emptyMap()));
        controlPlane.addSubscriberForTesting(new MessageSubscriber() {
            public void subscribe(String c) {
            }

            public void unsubscribe(String c) {
            }

            public List<RecordedMessage> getRecordedMessages(String c) {
                return recorded;
            }

            public List<RecordedMessage> getAllRecordedMessages() {
                return recorded;
            }

            public void close() {
            }
        });

        JsonNode status = controlPlane.status();

        assertThat(status.get("recordedMessages").size(), is(1_000));
        assertThat(status.get("recordedMessages").get(0).get("channel").asText(), endsWith("...(20000 chars)"));
        assertThat(MAPPER.writeValueAsString(status).length(), lessThan(600_000));
    }

    @Test(timeout = 30_000)
    public void shouldCutALongMessageNameInTheContextOfAGeneratedExample() throws Exception {
        // no explicit example, and a schema the generated example cannot satisfy, so each message reports an issue
        String spec = v2SpecSharingALongNamedMessage(1_000, 20_000)
            .replace(SHARED_MESSAGE, "{\"payload\":{\"type\":\"string\",\"not\":{\"type\":\"string\"}}");
        JsonNode issues = controlPlane.load(spec).get("validationIssues");

        assertThat(issues.size(), greaterThan(100));
        String context = issues.get(issues.size() - 1).get("context").asText();
        assertThat(context, startsWith("generated_example:nnn"));
        assertThat(context, endsWith("...(20000 chars)"));
        assertThat(MAPPER.writeValueAsString(controlPlane.status()).length(), lessThan(600_000));
    }
}
