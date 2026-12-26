package org.mockserver.async.publish;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

public class KafkaTopicsTest {

    @Test
    public void shouldAcceptTopicNamesKafkaAccepts() {
        for (String topic : new String[]{"orders", "user.signedup", "a_b-c.9", "...", "t".repeat(KafkaTopics.MAX_TOPIC_LENGTH)}) {
            assertThat(topic, KafkaTopics.problem(topic), is(nullValue()));
        }
    }

    @Test
    public void shouldRejectTopicNamesKafkaRejects() {
        assertThat(KafkaTopics.problem(null), is("is empty"));
        assertThat(KafkaTopics.problem(""), is("is empty"));
        assertThat(KafkaTopics.problem("."), containsString("which Kafka does not allow"));
        assertThat(KafkaTopics.problem(".."), containsString("which Kafka does not allow"));
        assertThat(KafkaTopics.problem("t".repeat(250)), is("is 250 characters long, more than the 249 Kafka allows"));
        assertThat(KafkaTopics.problem("t".repeat(40_000)), containsString("is 40000 characters long"));
        assertThat(KafkaTopics.problem("orders/created"), containsString("contains '/', and Kafka allows only a-z, A-Z, 0-9"));
        assertThat(KafkaTopics.problem("user/{userId}"), containsString("contains '/'"));
        assertThat(KafkaTopics.problem("with space"), containsString("contains U+0020"));
        assertThat(KafkaTopics.problem("café"), containsString("contains U+00E9"));
        assertThat(KafkaTopics.problem("line\nbreak"), containsString("contains U+000A"));
    }
}
