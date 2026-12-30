package org.mockserver.async.publish;

import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.internals.Topic;

/**
 * Whether Kafka accepts a channel's name as a topic. A send to a topic Kafka rejects cannot succeed, so the control plane
 * skips such a channel at load rather than failing at publish time.
 */
public final class KafkaTopics {

    /** Longest topic name Kafka accepts. */
    public static final int MAX_TOPIC_LENGTH = 249;

    private KafkaTopics() {
    }

    /** Null when Kafka accepts {@code topic} as a topic name, otherwise why it does not. */
    public static String problem(String topic) {
        if (topic == null || topic.isEmpty()) {
            return "is empty";
        }
        if (topic.length() > MAX_TOPIC_LENGTH) {
            return "is " + topic.length() + " characters long, more than the " + MAX_TOPIC_LENGTH + " Kafka allows";
        }
        if (topic.equals(".") || topic.equals("..")) {
            return "is '" + topic + "', which Kafka does not allow";
        }
        for (int i = 0; i < topic.length(); i++) {
            char c = topic.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '_' || c == '-')) {
                String shown = c > ' ' && c < 0x7f ? "'" + c + "'" : String.format("U+%04X", (int) c);
                return "contains " + shown + ", and Kafka allows only a-z, A-Z, 0-9, '.', '_' and '-'";
            }
        }
        try {
            Topic.validate(topic);
            return null;
        } catch (InvalidTopicException e) {
            return "is not a topic name Kafka accepts";
        }
    }

    /** Equal for two topic names Kafka cannot hold side by side, because it treats '.' and '_' as the same. */
    public static String collisionKey(String topic) {
        return Topic.unifyCollisionChars(topic);
    }
}
