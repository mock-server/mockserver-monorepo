package org.mockserver.async.subscribe;

import org.mockserver.async.ReportedText;

import java.util.concurrent.ConcurrentMap;

/**
 * Caps how many distinct topics an MQTT subscriber records. A wildcard subscription receives messages on every
 * topic matching its filter, and each new topic would otherwise get its own message store and its own metric label.
 */
final class MqttRecordedTopics {

    /** Most distinct topics, subscribed channels included, one MQTT subscriber records messages for. */
    static final int MAX_RECORDED_TOPICS = 1_000;

    private MqttRecordedTopics() {
    }

    /**
     * The store for {@code topic}, created when fewer than {@link #MAX_RECORDED_TOPICS} topics have one; null when the
     * topic is new and the limit is reached.
     */
    static BoundedMessageStore storeFor(ConcurrentMap<String, BoundedMessageStore> stores, String topic, int maxRecordedMessages) {
        BoundedMessageStore store = stores.get(topic);
        if (store != null || stores.size() >= MAX_RECORDED_TOPICS) {
            return store;
        }
        return stores.computeIfAbsent(topic, k -> new BoundedMessageStore(maxRecordedMessages));
    }

    static String limitReachedMessage(String subscriber, String topic) {
        return subscriber + " already records messages on " + MAX_RECORDED_TOPICS + " distinct topics (the limit,"
            + " MqttRecordedTopics.MAX_RECORDED_TOPICS); messages on further topics, starting with '" + ReportedText.name(topic)
            + "', are not recorded or counted. Subscribe with a narrower topic filter to verify them";
    }
}
