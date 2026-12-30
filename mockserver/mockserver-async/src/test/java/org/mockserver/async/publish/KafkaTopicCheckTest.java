package org.mockserver.async.publish;

import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.junit.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * A send to a topic the broker neither has nor creates waits for the producer's {@code max.block.ms}; the load asks the
 * broker once, within a bound, and skips only the topics it gets a definite answer for.
 */
public class KafkaTopicCheckTest {

    private static final Duration LIMIT = Duration.ofSeconds(5);

    private final AtomicLong now = new AtomicLong();

    @Test
    public void shouldKeepTopicsTheBrokerHasOrCreates() {
        FakeBroker broker = new FakeBroker(Set.of("orders"), true);

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("orders", "created.on.first.use"), broker, LIMIT, now::get);

        assertThat(result.getProblems().isEmpty(), is(true));
        assertThat(result.getMissing().isEmpty(), is(true));
        assertThat(result.getUnchecked(), is(0));
        assertThat(result.getUncheckedReason(), is(nullValue()));
        assertThat("an existing topic is not asked about again", broker.askedFor, is(List.of("created.on.first.use")));
    }

    @Test
    public void shouldSkipATopicTheBrokerNeitherHasNorCreates() {
        FakeBroker broker = new FakeBroker(Set.of("orders"), false);

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("orders", "unknown", "also.unknown"), broker, LIMIT, now::get);

        assertThat("a missing topic is only not published to", result.getProblems().isEmpty(), is(true));
        assertThat(result.getMissing().keySet(), is(new LinkedHashSet<>(List.of("unknown", "also.unknown"))));
        assertThat(result.getMissing().get("unknown"), is("is not a topic on the broker, and the broker does not create"
            + " topics when they are first used"));
        assertThat(result.getUnchecked(), is(0));
    }

    @Test
    public void shouldSkipATopicThatCollidesWithATopicOnTheBrokerWithoutAskingForIt() {
        FakeBroker broker = new FakeBroker(Set.of("user.signed_up"), true);

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("user_signed.up"), broker, LIMIT, now::get);

        assertThat(result.getProblems().get("user_signed.up"), containsString("collides with the topic 'user.signed_up' on the broker"));
        assertThat(broker.askedFor, is(empty()));
    }

    @Test
    public void shouldSkipATopicTheBrokerRefusesOrThePrincipalMayNotUse() {
        FakeBroker broker = new FakeBroker(Set.of(), true);
        broker.failures.put("refused", new InvalidTopicException("Topic 'refused' is invalid"));
        broker.failures.put("forbidden", new TopicAuthorizationException(Set.of("forbidden")));

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("refused", "forbidden", "fine"), broker, LIMIT, now::get);

        assertThat(result.getProblems().get("refused"), is("is refused by the broker as a topic name"));
        assertThat(result.getProblems().get("forbidden"), is("may not be used by the configured Kafka principal"));
        assertThat(result.getProblems().size(), is(2));
        assertThat(broker.askedFor, is(List.of("refused", "forbidden", "fine")));
    }

    @Test
    public void shouldKeepEveryTopicWhenTheBrokerCannotListItsTopics() {
        FakeBroker broker = new FakeBroker(Set.of(), false);
        broker.listFailure = new TimeoutException("Timeout expired while fetching topic metadata");

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("a", "b", "a"), broker, LIMIT, now::get);

        assertThat(result.getProblems().isEmpty(), is(true));
        assertThat(result.getUnchecked(), is(2));
        assertThat(result.getUncheckedReason(), is("TimeoutException: Timeout expired while fetching topic metadata"));
        assertThat(broker.listTimeout, is(LIMIT));
    }

    @Test
    public void shouldStopAskingAndKeepTheRestWhenTheBrokerDoesNotAnswer() {
        FakeBroker broker = new FakeBroker(Set.of(), false);
        broker.failures.put("b", new TimeoutException("Timeout expired while fetching topic metadata"));

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("a", "b", "c", "d"), broker, LIMIT, now::get);

        assertThat("a definite answer before the timeout still counts", result.getMissing().keySet(), is(Set.of("a")));
        assertThat(result.getUnchecked(), is(3));
        assertThat(broker.askedFor, is(List.of("a", "b")));
    }

    @Test
    public void shouldKeepTheRestWhenAnUnexpectedBrokerErrorStopsTheCheck() {
        FakeBroker broker = new FakeBroker(Set.of(), false);
        broker.failures.put("a", new KafkaException("Unexpected error fetching metadata for topic a"));

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(List.of("a", "b"), broker, LIMIT, now::get);

        assertThat(result.getProblems().isEmpty(), is(true));
        assertThat(result.getUnchecked(), is(2));
        assertThat(result.getUncheckedReason(), containsString("KafkaException: Unexpected error"));
    }

    @Test(timeout = 30_000)
    public void shouldCloseTheConsumerBehindTheBroker() {
        KafkaTopicCheck.Broker broker = KafkaTopicCheck.connect("127.0.0.1:1", null);
        broker.close();

        try {
            broker.listTopics(Duration.ofMillis(1));
            throw new AssertionError("the consumer was not closed");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("closed"));
        }
    }

    @Test
    public void shouldTakeNoLongerThanTheLimitHoweverManyTopicsThereAre() {
        FakeBroker broker = new FakeBroker(Set.of(), true);
        broker.answerTakes = Duration.ofSeconds(1);
        List<String> topics = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            topics.add("topic-" + i);
        }

        KafkaTopicCheck.Result result = KafkaTopicCheck.check(topics, broker, LIMIT, now::get);

        assertThat(broker.askedFor.size(), is(5));
        assertThat(result.getUnchecked(), is(95));
        assertThat(result.getUncheckedReason(), is("the check took longer than 5000 ms"));
        for (Duration timeout : broker.askTimeouts) {
            assertThat(timeout.compareTo(LIMIT), lessThanOrEqualTo(0));
        }
        assertThat("each ask is bounded by what is left", broker.askTimeouts.get(4), is(Duration.ofSeconds(1)));
    }

    private class FakeBroker implements KafkaTopicCheck.Broker {
        private final Set<String> topics;
        private final boolean createsOnFirstUse;
        private final Map<String, KafkaException> failures = new HashMap<>();
        private final List<String> askedFor = new ArrayList<>();
        private final List<Duration> askTimeouts = new ArrayList<>();
        private KafkaException listFailure;
        private Duration listTimeout;
        private Duration answerTakes = Duration.ZERO;

        FakeBroker(Set<String> topics, boolean createsOnFirstUse) {
            this.topics = topics;
            this.createsOnFirstUse = createsOnFirstUse;
        }

        @Override
        public Map<String, List<PartitionInfo>> listTopics(Duration timeout) {
            listTimeout = timeout;
            if (listFailure != null) {
                throw listFailure;
            }
            Map<String, List<PartitionInfo>> listed = new HashMap<>();
            for (String topic : topics) {
                listed.put(topic, partitions(topic));
            }
            return listed;
        }

        @Override
        public List<PartitionInfo> partitionsFor(String topic, Duration timeout) {
            askedFor.add(topic);
            askTimeouts.add(timeout);
            now.addAndGet(answerTakes.toNanos());
            if (failures.containsKey(topic)) {
                throw failures.get(topic);
            }
            return createsOnFirstUse ? partitions(topic) : List.of();
        }

        @Override
        public void close() {
        }

        private List<PartitionInfo> partitions(String topic) {
            Node node = new Node(1, "localhost", 9092);
            return List.of(new PartitionInfo(topic, 0, node, new Node[]{node}, new Node[]{node}));
        }
    }
}
