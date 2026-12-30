package org.mockserver.async.controlplane;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Test;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.mockserver.async.ReportedText;
import org.mockserver.async.publish.KafkaTopicCheck;
import org.mockserver.async.publish.MessagePublisher;
import org.mockserver.async.subscribe.MessageSubscriber;
import org.mockserver.async.subscribe.RecordedMessage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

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
    public void shouldReportAndNotUseTheLaterOfTwoChannelsWhoseTopicsCollide() {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(recording(sentTo));
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true", "user.signed_up", "orders", "user_signed.up"));

            assertThat(new HashSet<>(sentTo), is(Set.of("user.signed_up", "orders")));
            List<JsonNode> issues = issues(response);
            assertThat(issues.size(), is(1));
            assertThat(issues.get(0).get("channel").asText(), is("user_signed.up"));
            assertThat(issues.get(0).get("context").asText(), is("kafka_topic"));
            assertThat(issues.get(0).get("errors").asText(), containsString("collides with the channel 'user.signed_up',"
                + " because Kafka treats '.' and '_' in topic names as the same character"));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldReportAndNotUseTopicsTheBrokerNeitherHasNorCreates() {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        BrokerWithTopics broker = new BrokerWithTopics(Set.of("orders", "user.signed_up"));
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(recording(sentTo),
            (bootstrapServers, security) -> broker);
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true", "orders", "unknown", "user_signed.up"));

            assertThat("the broker check is closed once", broker.closes.get(), is(1));
            assertThat(sentTo, is(List.of("orders")));
            List<JsonNode> issues = issues(response);
            assertThat(issues.size(), is(2));
            assertThat(issues.get(0).get("channel").asText(), is("unknown"));
            assertThat(issues.get(0).get("context").asText(), is("kafka_topic"));
            assertThat(issues.get(0).get("errors").asText(), is("not published to Kafka: the channel name, used as the"
                + " topic, is not a topic on the broker, and the broker does not create topics when they are first used"));
            assertThat(issues.get(1).get("channel").asText(), is("user_signed.up"));
            assertThat(issues.get(1).get("errors").asText(), is("not published to or consumed from Kafka: the channel name,"
                + " used as the topic, collides with the topic 'user.signed_up' on the broker, because Kafka treats '.' and"
                + " '_' in topic names as the same character"));
            assertThat("every channel is still loaded", recorded.status().get("channels").size(), is(3));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldStillConsumeFromATopicTheBrokerDoesNotHaveYetWhenOnlyConsuming() {
        AtomicInteger connections = new AtomicInteger();
        List<String> subscribedTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaClients(recording(new ArrayList<>()),
            subscribing(subscribedTo), (bootstrapServers, security) -> {
                connections.incrementAndGet();
                return new BrokerWithTopics(Set.of("orders", "user.signed_up"));
            });
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":false,\"consume\":true", "orders", "created.later", "user_signed.up"));

            assertThat("the broker is asked about topics for a consume-only load", connections.get(), is(1));
            assertThat("a topic created after the load is still consumed from", subscribedTo, is(List.of("orders", "created.later")));
            List<JsonNode> issues = issues(response);
            assertThat(issues.size(), is(1));
            assertThat(issues.get(0).get("channel").asText(), is("user_signed.up"));
            assertThat(issues.get(0).get("errors").asText(), org.hamcrest.Matchers.startsWith("not published to or consumed from Kafka:"
                + " the channel name, used as the topic, collides with the topic 'user.signed_up' on the broker"));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldConsumeFromButNotPublishToATopicTheBrokerDoesNotHaveYet() {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        List<String> subscribedTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaClients(recording(sentTo), subscribing(subscribedTo),
            (bootstrapServers, security) -> new BrokerWithTopics(Set.of("orders")));
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true,\"consume\":true", "orders", "created.later"));

            assertThat(sentTo, is(List.of("orders")));
            assertThat(subscribedTo, is(List.of("orders", "created.later")));
            List<JsonNode> issues = issues(response);
            assertThat(issues.size(), is(1));
            assertThat(issues.get(0).get("channel").asText(), is("created.later"));
            assertThat(issues.get(0).get("errors").asText(), is("not published to Kafka: the channel name, used as the topic,"
                + " is not a topic on the broker, and the broker does not create topics when they are first used; it is still"
                + " consumed from, so its messages are recorded once the topic is created"));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldAnswerStatusAndVerifyWhileTheBrokerIsAskedAboutTopics() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        List<String> subscribedTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaClients(recording(new ArrayList<>()),
            subscribing(subscribedTo), (bootstrapServers, security) -> new SlowBroker(Set.of("orders", "user.signed_up"), asked, answer));
        ExecutorService executor = Executors.newCachedThreadPool();
        try {
            String verification = "{\"channel\":\"orders\"}";
            recorded.status();
            recorded.verify(verification);
            Future<JsonNode> load = executor.submit(() -> recorded.load(body(",\"publishOnLoad\":false,\"consume\":true",
                "orders", "created.later", "user_signed.up")));
            assertThat("the load is asking the broker", asked.await(10, TimeUnit.SECONDS), is(true));

            assertThat("status is answered while the broker is asked", millisToRun(executor, recorded::status), lessThan(200L));
            assertThat("verify is answered while the broker is asked", millisToRun(executor, () -> recorded.verify(verification)), lessThan(200L));

            answer.countDown();
            JsonNode response = load.get(10, TimeUnit.SECONDS);
            assertThat(subscribedTo, is(List.of("orders", "created.later")));
            List<JsonNode> issues = issues(response);
            assertThat("the load response still lists what the broker said", issues.size(), is(1));
            assertThat(issues.get(0).get("channel").asText(), is("user_signed.up"));
            assertThat(issues.get(0).get("errors").asText(), org.hamcrest.Matchers.startsWith("not published to or consumed from Kafka:"
                + " the channel name, used as the topic, collides with the topic 'user.signed_up' on the broker"));
        } finally {
            answer.countDown();
            executor.shutdownNow();
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldCancelALoadWhenAResetHappensWhileTheBrokerIsAskedAboutTopics() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        List<String> subscribedTo = new CopyOnWriteArrayList<>();
        SlowBroker broker = new SlowBroker(Set.of("orders"), asked, answer);
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaClients(recording(new ArrayList<>()),
            subscribing(subscribedTo), (bootstrapServers, security) -> broker);
        ExecutorService executor = Executors.newCachedThreadPool();
        try {
            Future<JsonNode> load = executor.submit(() -> recorded.load(body(",\"publishOnLoad\":false,\"consume\":true", "orders")));
            assertThat("the load is asking the broker", asked.await(10, TimeUnit.SECONDS), is(true));

            assertThat("reset is not held up by the broker check", millisToRun(executor, () -> {
                recorded.reset();
                return null;
            }), lessThan(200L));

            answer.countDown();
            try {
                load.get(10, TimeUnit.SECONDS);
                throw new AssertionError("a load whose broker check outlived a reset must not connect");
            } catch (ExecutionException e) {
                assertThat(e.getCause().getMessage(), containsString("a reset or stop happened while this load waited for the Kafka broker"));
            }
            assertThat("nothing is subscribed to after the reset", subscribedTo, is(List.of()));
            assertThat("the broker check is closed once", broker.closes.get(), is(1));
            assertThat(recorded.status().get("loaded").asBoolean(), is(false));
        } finally {
            answer.countDown();
            executor.shutdownNow();
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldUseEveryChannelWhenTheTopicCheckCannotReachTheBroker() {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(recording(sentTo),
            (bootstrapServers, security) -> {
                throw new KafkaException("Failed to construct kafka consumer");
            });
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true", "orders", "unknown"));

            assertThat(sentTo, is(List.of("orders", "unknown")));
            assertThat(response.has("validationIssues"), is(false));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldCloseTheBrokerCheckAndUseEveryChannelWhenTheCheckThrows() {
        List<String> sentTo = new CopyOnWriteArrayList<>();
        BrokerWithTopics broker = new BrokerWithTopics(Set.of()) {
            @Override
            public Map<String, List<PartitionInfo>> listTopics(Duration timeout) {
                throw new IllegalStateException("unexpected");
            }
        };
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(recording(sentTo),
            (bootstrapServers, security) -> broker);
        try {
            JsonNode response = recorded.load(body(",\"publishOnLoad\":true", "orders", "unknown"));

            assertThat("the broker check is closed once", broker.closes.get(), is(1));
            assertThat(sentTo, is(List.of("orders", "unknown")));
            assertThat(response.has("validationIssues"), is(false));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldNotAskTheBrokerAboutTopicsWhenNothingIsPublishedOrConsumed() {
        AtomicInteger connections = new AtomicInteger();
        AsyncApiControlPlaneImpl recorded = AsyncApiControlPlaneImpl.withKafkaPublisher(recording(new ArrayList<>()),
            (bootstrapServers, security) -> {
                connections.incrementAndGet();
                return new BrokerWithTopics(Set.of());
            });
        try {
            recorded.load(body(",\"publishOnLoad\":false", "orders"));

            assertThat(connections.get(), is(0));
        } finally {
            recorded.reset();
        }
    }

    @Test(timeout = 30_000)
    public void shouldReportNoKafkaTopicIssueWithoutAKafkaBroker() {
        JsonNode response = controlPlane.load(spec("orders/created"));

        assertThat(response.has("validationIssues"), is(false));
    }

    private static MessagePublisher recording(List<String> sentTo) {
        return new MessagePublisher() {
            @Override
            public void publish(String channel, String payload) {
                sentTo.add(channel);
            }

            @Override
            public void close() {
            }
        };
    }

    private static MessageSubscriber subscribing(List<String> subscribedTo) {
        return new MessageSubscriber() {
            @Override
            public void subscribe(String channel) {
                subscribedTo.add(channel);
            }

            @Override
            public void unsubscribe(String channel) {
            }

            @Override
            public List<RecordedMessage> getRecordedMessages(String channel) {
                return List.of();
            }

            @Override
            public List<RecordedMessage> getAllRecordedMessages() {
                return List.of();
            }

            @Override
            public void close() {
            }
        };
    }

    /** A broker with the given topics, which does not create a topic when it is first used. */
    private static class BrokerWithTopics implements KafkaTopicCheck.Broker {
        private final Set<String> topics;
        final AtomicInteger closes = new AtomicInteger();

        BrokerWithTopics(Set<String> topics) {
            this.topics = topics;
        }

        @Override
        public Map<String, List<PartitionInfo>> listTopics(Duration timeout) {
            Map<String, List<PartitionInfo>> listed = new HashMap<>();
            Node node = new Node(1, "localhost", 9092);
            for (String topic : topics) {
                listed.put(topic, List.of(new PartitionInfo(topic, 0, node, new Node[]{node}, new Node[]{node})));
            }
            return listed;
        }

        @Override
        public List<PartitionInfo> partitionsFor(String topic, Duration timeout) {
            return List.of();
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    /** As {@link BrokerWithTopics}, but lists its topics only once {@code answer} is counted down. */
    private static class SlowBroker extends BrokerWithTopics {
        private final CountDownLatch asked;
        private final CountDownLatch answer;

        SlowBroker(Set<String> topics, CountDownLatch asked, CountDownLatch answer) {
            super(topics);
            this.asked = asked;
            this.answer = answer;
        }

        @Override
        public Map<String, List<PartitionInfo>> listTopics(Duration timeout) {
            asked.countDown();
            try {
                answer.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.listTopics(timeout);
        }
    }

    // how long call took on another thread, or Long.MAX_VALUE if it had not returned after 5 seconds
    private static long millisToRun(ExecutorService executor, Callable<?> call) throws Exception {
        Future<Long> took = executor.submit(() -> {
            long start = System.nanoTime();
            call.call();
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        });
        try {
            return took.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return Long.MAX_VALUE;
        }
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
