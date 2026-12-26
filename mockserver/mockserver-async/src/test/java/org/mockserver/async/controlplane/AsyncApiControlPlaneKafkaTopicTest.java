package org.mockserver.async.controlplane;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Test;
import org.mockserver.async.ReportedText;
import org.mockserver.async.publish.MessagePublisher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

/**
 * A channel name is used as the Kafka topic, and a send to a topic Kafka rejects cannot succeed, so such a channel is
 * reported at load and nothing is sent to it. Where the broker is not listening, any send would block for the producer's
 * {@code max.block.ms} (60 seconds), past each test's timeout; the scheduled test records every send instead.
 */
public class AsyncApiControlPlaneKafkaTopicTest {

    private static final String UNREACHABLE_BROKER = "127.0.0.1:1";

    private final AsyncApiControlPlaneImpl controlPlane = new AsyncApiControlPlaneImpl();

    @After
    public void tearDown() {
        controlPlane.reset();
    }

    @Test(timeout = 30_000)
    public void shouldReportAndNotPublishToChannelsKafkaCannotUseAsTopics() {
        JsonNode response = controlPlane.load(body(",\"publishOnLoad\":true", "orders/created", "t".repeat(250), "t".repeat(40_000)));

        assertThat(response.get("loaded").asBoolean(), is(true));
        List<JsonNode> issues = issues(response);
        assertThat(issues.size(), is(3));
        assertIssue(issues.get(0), "orders/created", "the channel name, used as the topic, contains '/'");
        assertIssue(issues.get(1), ReportedText.name("t".repeat(250)), "is 250 characters long, more than the 249 Kafka allows");
        assertIssue(issues.get(2), ReportedText.name("t".repeat(40_000)), "is 40000 characters long");
        assertThat(issues.get(2).toString().length(), lessThan(600));
        assertThat("every channel is still loaded", controlPlane.status().get("channels").size(), is(3));
    }

    @Test(timeout = 30_000)
    public void shouldPublishOnLoadAndOnAScheduleOnlyToChannelsKafkaCanUseAsTopics() throws Exception {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(new MessagePublisher() {
            @Override
            public void publish(String channel, String payload) {
                sentTo.add(channel);
            }

            @Override
            public void close() {
            }
        });
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true,\"publishIntervalMillis\":100", "user/{id}", "orders", "."));

            assertThat("publish-on-load sent to the usable channel", sentTo, hasItem("orders"));
            int sentOnLoad = sentTo.size();
            long deadline = System.currentTimeMillis() + 10_000;
            while (sentTo.size() <= sentOnLoad + 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat("scheduled cycles ran", sentTo.size(), greaterThan(sentOnLoad + 2));
            assertThat("nothing was sent to a channel Kafka cannot use as a topic", new HashSet<>(sentTo), is(Set.of("orders")));
            assertThat(issues(response).size(), is(2));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldReportNoKafkaTopicIssueWithoutAKafkaBroker() {
        JsonNode response = controlPlane.load(spec("orders/created"));

        assertThat(response.has("validationIssues"), is(false));
    }

    private static void assertIssue(JsonNode issue, String channel, String reason) {
        assertThat(issue.get("channel").asText(), is(channel));
        assertThat(issue.get("context").asText(), is("kafka_topic"));
        assertThat(issue.get("errors").asText(), org.hamcrest.Matchers.startsWith("not published to or consumed from Kafka:"));
        assertThat(issue.get("errors").asText(), containsString(reason));
        assertThat(issue.get("errors").asText(), containsString("Kafka topic names are 1 to 249 characters of a-z, A-Z, 0-9, '.', '_' and '-'"));
    }

    private static List<JsonNode> issues(JsonNode response) {
        List<JsonNode> issues = new ArrayList<>();
        if (response.has("validationIssues")) {
            response.get("validationIssues").forEach(issues::add);
        }
        return issues;
    }

    private static String body(String brokerOptions, String... channels) {
        return "{\"spec\":" + spec(channels) + ",\"brokerConfig\":{\"kafkaBootstrapServers\":\"" + UNREACHABLE_BROKER + "\"" + brokerOptions + "}}";
    }

    private static String spec(String... channels) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"2.6.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int i = 0; i < channels.length; i++) {
            spec.append(i > 0 ? "," : "").append('"').append(channels[i])
                .append("\":{\"subscribe\":{\"message\":{\"payload\":{\"type\":\"string\",\"example\":\"x\"}}}}");
        }
        return spec.append("}}").toString();
    }
}
