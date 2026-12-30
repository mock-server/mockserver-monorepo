package org.mockserver.async.publish;

import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.mockserver.async.ReportedText;
import org.mockserver.async.security.KafkaSecurity;
import org.mockserver.async.security.KafkaSecurityProperties;

import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Asks the broker, once at load and within {@link #MAX_CHECK_TIME}, which topics can be used. A send to a topic the
 * broker does not have and will not create waits for the producer's {@code max.block.ms}, so the control plane does not
 * publish to such a topic; it still consumes from it, since the topic may be created later. Only a definite answer
 * counts: a topic the check could not settle in time, for example because the broker is not reachable yet, is used as
 * before.
 */
public final class KafkaTopicCheck {

    /** Longest the whole check may take, however many topics there are. */
    public static final Duration MAX_CHECK_TIME = Duration.ofSeconds(5);

    /** The broker's view of its topics; a {@link KafkaConsumer} outside tests. */
    public interface Broker extends AutoCloseable {

        /** The broker's topics; creates none. */
        Map<String, List<PartitionInfo>> listTopics(Duration timeout);

        /** The topic's partitions, empty if the broker neither has the topic nor creates it on first use. */
        List<PartitionInfo> partitionsFor(String topic, Duration timeout);

        @Override
        void close();
    }

    /** Opens a {@link Broker} for the given bootstrap servers and security. */
    @FunctionalInterface
    public interface Connector {
        Broker connect(String bootstrapServers, KafkaSecurity security);
    }

    /**
     * What the check found: the topics not to use at all, the topics not to publish to, each with its reason, and the
     * topics it could not settle.
     */
    public static final class Result {
        /** No topic to skip, and none unsettled. */
        public static final Result NOTHING_FOUND = new Result(Map.of(), Map.of(), 0, null);

        private final Map<String, String> problems;
        private final Map<String, String> missing;
        private final int unchecked;
        private final String uncheckedReason;

        Result(Map<String, String> problems, Map<String, String> missing, int unchecked, String uncheckedReason) {
            this.problems = Collections.unmodifiableMap(problems);
            this.missing = Collections.unmodifiableMap(missing);
            this.unchecked = unchecked;
            this.uncheckedReason = uncheckedReason;
        }

        /** Each topic not to publish to or consume from, in the order given, with why it cannot be used. */
        public Map<String, String> getProblems() {
            return problems;
        }

        /**
         * Each topic the broker neither has nor creates, in the order given, with why: not to publish to, since a send
         * would wait for {@code max.block.ms}, but still to consume from, since it may be created later.
         */
        public Map<String, String> getMissing() {
            return missing;
        }

        /** How many topics the check could not settle; they are used as before. */
        public int getUnchecked() {
            return unchecked;
        }

        /** Why some topics could not be settled, or null when every topic was. */
        public String getUncheckedReason() {
            return uncheckedReason;
        }
    }

    private KafkaTopicCheck() {
    }

    /** Opens a {@link Broker} backed by a short-lived consumer that may create a topic only where the broker allows it. */
    public static Broker connect(String bootstrapServers, KafkaSecurity security) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        // as the producer and the subscriber do: a broker that creates topics on first use creates them here
        props.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "true");
        KafkaSecurityProperties.applySecurity(props, security);
        KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(props);
        return new Broker() {
            @Override
            public Map<String, List<PartitionInfo>> listTopics(Duration timeout) {
                return consumer.listTopics(timeout);
            }

            @Override
            public List<PartitionInfo> partitionsFor(String topic, Duration timeout) {
                return consumer.partitionsFor(topic, timeout);
            }

            @Override
            public void close() {
                consumer.close(CloseOptions.timeout(Duration.ofSeconds(1)));
            }
        };
    }

    /** Checks {@code topics} against {@code broker}, taking at most about {@code limit} in all. */
    public static Result check(Collection<String> topics, Broker broker, Duration limit, LongSupplier nanoTime) {
        long deadline = nanoTime.getAsLong() + limit.toNanos();
        Set<String> existing;
        try {
            existing = broker.listTopics(limit).keySet();
        } catch (KafkaException e) {
            return new Result(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashSet<>(topics).size(), describe(e));
        }
        Map<String, String> existingByCollisionKey = new HashMap<>();
        for (String topic : existing) {
            existingByCollisionKey.putIfAbsent(KafkaTopics.collisionKey(topic), topic);
        }
        Map<String, String> problems = new LinkedHashMap<>();
        Map<String, String> absent = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String topic : new LinkedHashSet<>(topics)) {
            if (existing.contains(topic)) {
                continue;
            }
            String clash = existingByCollisionKey.get(KafkaTopics.collisionKey(topic));
            if (clash != null) {
                problems.put(topic, "collides with the topic '" + ReportedText.name(clash) + "' on the broker, because Kafka"
                    + " treats '.' and '_' in topic names as the same character");
            } else {
                missing.add(topic);
            }
        }
        for (int i = 0; i < missing.size(); i++) {
            long remaining = deadline - nanoTime.getAsLong();
            if (remaining <= 0) {
                return new Result(problems, absent, missing.size() - i, "the check took longer than " + limit.toMillis() + " ms");
            }
            String topic = missing.get(i);
            try {
                List<PartitionInfo> partitions = broker.partitionsFor(topic, Duration.ofNanos(remaining));
                if (partitions == null || partitions.isEmpty()) {
                    absent.put(topic, "is not a topic on the broker, and the broker does not create topics when they"
                        + " are first used");
                }
            } catch (InvalidTopicException e) {
                problems.put(topic, "is refused by the broker as a topic name");
            } catch (TopicAuthorizationException e) {
                problems.put(topic, "may not be used by the configured Kafka principal");
            } catch (KafkaException e) {
                return new Result(problems, absent, missing.size() - i, describe(e));
            }
        }
        return new Result(problems, absent, 0, null);
    }

    private static String describe(KafkaException e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + ReportedText.cut(message, 200));
    }
}
