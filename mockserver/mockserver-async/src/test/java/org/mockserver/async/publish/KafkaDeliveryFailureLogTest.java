package org.mockserver.async.publish;

import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * Kafka puts the whole topic name in the text of a failed delivery, and the producer calls back once per message, so
 * the warnings from one publish cycle are cut and counted rather than written in full for every message.
 */
public class KafkaDeliveryFailureLogTest {

    private static final String SCHEMA = "{\"type\":\"record\",\"name\":\"Order\",\"fields\":[{\"name\":\"id\",\"type\":\"int\"}]}";

    @Mock
    private KafkaProducer<String, String> producer;
    @Mock
    private KafkaProducer<String, byte[]> avroProducer;

    private final List<String> warnings = new ArrayList<>();

    @Before
    public void setUp() {
        openMocks(this);
    }

    @Test
    public void shouldCutAndCountTheDeliveryFailuresOfOneFlush() {
        String topic = "t".repeat(30_000);
        TimeoutException cause = new TimeoutException("Topic " + topic + " not present in metadata after 60000 ms.");
        failEverySend(producer, cause);
        KafkaMessagePublisher publisher = new KafkaMessagePublisher(producer, warnings::add);

        for (int i = 0; i < 1000; i++) {
            publisher.publish(topic, "{}");
        }
        RuntimeException failure = flush(publisher);

        assertBounded(warnings, "message", 990, cause);
        assertThat(failure.getMessage().length(), lessThan(400));
        assertThat(failure.getMessage(), containsString("...(30000 chars)"));
    }

    @Test
    public void shouldCountAgainForEachFlush() {
        failEverySend(producer, new TimeoutException("broker unreachable"));
        KafkaMessagePublisher publisher = new KafkaMessagePublisher(producer, warnings::add);

        for (int cycle = 0; cycle < 2; cycle++) {
            for (int i = 0; i < 12; i++) {
                publisher.publish("orders", "{}");
            }
            flush(publisher);
        }

        assertThat(warnings, hasSize(22));
        assertThat(warnings.get(0), is("Failed to deliver message to Kafka topic 'orders': broker unreachable"));
        assertThat(warnings.get(10), containsString("2 more messages"));
        assertThat(warnings.get(11), is("Failed to deliver message to Kafka topic 'orders': broker unreachable"));
    }

    @Test
    public void shouldLogNoCountLineWhenEveryFailureWasLogged() {
        failEverySend(producer, new TimeoutException("broker unreachable"));
        KafkaMessagePublisher publisher = new KafkaMessagePublisher(producer, warnings::add);

        for (int i = 0; i < 10; i++) {
            publisher.publish("orders", "{}");
        }
        flush(publisher);

        assertThat(warnings, hasSize(10));
    }

    @Test
    public void shouldCountTheFailuresEvenWhenTheFlushItselfFails() {
        failEverySend(producer, new TimeoutException("broker unreachable"));
        doThrow(new IllegalStateException("producer closed")).when(producer).flush();
        KafkaMessagePublisher publisher = new KafkaMessagePublisher(producer, warnings::add);

        for (int i = 0; i < 12; i++) {
            publisher.publish("orders", "{}");
        }
        try {
            publisher.flush();
        } catch (IllegalStateException expected) {
            // the flush failure reaches the caller
        }

        assertThat(warnings, hasSize(11));
        assertThat(warnings.get(10), containsString("2 more messages"));
    }

    @Test
    public void shouldCutAndCountTheAvroDeliveryFailuresOfOneFlush() {
        String topic = "t".repeat(30_000);
        TimeoutException cause = new TimeoutException("Topic " + topic + " not present in metadata after 60000 ms.");
        failEverySend(avroProducer, cause);
        KafkaAvroMessagePublisher publisher = new KafkaAvroMessagePublisher(avroProducer, SCHEMA, null, 1, warnings::add);

        for (int i = 0; i < 1000; i++) {
            publisher.publish(topic, "{\"id\":1}");
        }
        RuntimeException failure = flush(publisher);

        assertBounded(warnings, "Avro message", 990, cause);
        assertThat(failure.getMessage().length(), lessThan(400));
    }

    private static void assertBounded(List<String> warnings, String description, int unlogged, Exception cause) {
        assertThat(warnings, hasSize(11));
        assertThat(warnings.subList(0, 10), everyItem(org.hamcrest.Matchers.startsWith("Failed to deliver " + description + " to Kafka topic 'ttt")));
        assertThat(warnings.subList(0, 10), everyItem(containsString("...(30000 chars)': Topic ttt")));
        assertThat(warnings.subList(0, 10), everyItem(endsWith("...(" + cause.getMessage().length() + " chars)")));
        for (String warning : warnings) {
            assertThat(warning.length(), lessThan(400));
        }
        assertThat(warnings.get(10), is("Failed to deliver " + unlogged + " more " + description + "s to Kafka, not logged"
            + " (ReportedText.MAX_REPORTED_FAILURES)"));
    }

    private static RuntimeException flush(MessagePublisher publisher) {
        try {
            publisher.flush();
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError("flush should have reported the failed deliveries");
    }

    private static <V> void failEverySend(KafkaProducer<String, V> producer, Exception cause) {
        doAnswer(invocation -> {
            Callback callback = invocation.getArgument(1);
            callback.onCompletion(null, cause);
            return null;
        }).when(producer).send(any(ProducerRecord.class), any(Callback.class));
    }
}
