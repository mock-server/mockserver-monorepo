package org.mockserver.async.controlplane;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.test.DockerAvailability;
import org.mockserver.test.TestContainerImages;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Loads against a live broker that does not create topics on first use. A send to a topic such a broker does not have
 * waits for the producer's {@code max.block.ms} (60 seconds), so the load asks the broker which topics it has and does
 * not publish to the others, but still consumes from them, since an application may create them later.
 * <p>
 * Docker-gated: SKIPS (does not fail) when Docker is not available.
 */
public class AsyncApiControlPlaneKafkaNoAutoCreateLiveBrokerIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PAYLOAD = "{\"orderId\":42}";

    private static KafkaContainer kafka;

    private final AsyncApiControlPlaneImpl controlPlane = new AsyncApiControlPlaneImpl();

    @BeforeClass
    public static void checkDockerAndStartKafka() throws Exception {
        Assume.assumeTrue("Docker is not available — skipping Kafka no-auto-create live-broker test",
            DockerAvailability.isAvailable(
                () -> org.testcontainers.DockerClientFactory.instance().isDockerAvailable()));

        kafka = new KafkaContainer(DockerImageName.parse(TestContainerImages.CP_KAFKA).asCompatibleSubstituteFor(TestContainerImages.publicRepository("cp-kafka")))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        kafka.start();
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic("orders.existing", 1, (short) 1), new NewTopic("payments.made", 1, (short) 1)))
                .all().get(30, TimeUnit.SECONDS);
        }
    }

    @AfterClass
    public static void stopKafka() {
        if (kafka != null && kafka.isRunning()) {
            kafka.stop();
        }
    }

    @After
    public void tearDown() {
        controlPlane.reset();
    }

    @Test(timeout = 120_000)
    public void loadShouldSkipTopicsTheBrokerDoesNotHaveWithoutWaitingOnThem() throws Exception {
        long started = System.nanoTime();
        JsonNode loadResult = controlPlane.load(body("orders.existing", "orders.unknown", "payments_made"));
        long loadMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat("the load did not wait for the producer's max.block.ms", loadMillis, lessThan(30_000L));
        JsonNode issues = loadResult.get("validationIssues");
        assertThat(issues.size(), is(2));
        assertThat(issues.get(0).get("channel").asText(), is("orders.unknown"));
        assertThat(issues.get(0).get("context").asText(), is("kafka_topic"));
        assertThat(issues.get(0).get("errors").asText(), is("not published to Kafka: the channel name, used as the topic, is"
            + " not a topic on the broker, and the broker does not create topics when they are first used; it is still"
            + " consumed from, so its messages are recorded once the topic is created"));
        assertThat(issues.get(1).get("channel").asText(), is("payments_made"));
        assertThat(issues.get(1).get("errors").asText(), containsString("collides with the topic 'payments.made' on the broker"));

        assertThat(consumeOne("orders.existing"), is(PAYLOAD));
        JsonNode status = awaitRecordedMessages(1, TimeUnit.SECONDS.toMillis(30));
        assertThat(status.has("lastPublishFailure"), is(false));
        assertThat(status.get("recordedMessages").size(), is(1));
        assertThat(status.get("recordedMessages").get(0).get("channel").asText(), is("orders.existing"));

        createTopicAndProduce("orders.unknown", "{\"orderId\":43}");
        status = awaitRecordedMessages(2, TimeUnit.SECONDS.toMillis(60));
        assertThat("a topic created after the load is consumed from", status.get("recordedMessages").size(), is(2));
        Set<String> channels = new HashSet<>();
        status.get("recordedMessages").forEach(message -> channels.add(message.get("channel").asText()));
        assertThat(channels, is(Set.of("orders.existing", "orders.unknown")));
    }

    private static void createTopicAndProduce(String topic, String value) throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>(topic, value)).get(30, TimeUnit.SECONDS);
        }
    }

    private static String body(String... topics) throws Exception {
        ObjectNode channels = MAPPER.createObjectNode();
        for (String topic : topics) {
            ObjectNode payload = MAPPER.createObjectNode().put("type", "object");
            payload.putObject("example").put("orderId", 42);
            ObjectNode channel = channels.putObject(topic);
            channel.putObject("publish").putObject("message").set("payload", payload);
        }
        ObjectNode spec = MAPPER.createObjectNode().put("asyncapi", "2.6.0");
        spec.putObject("info").put("title", "No auto-create").put("version", "1.0.0");
        spec.set("channels", channels);

        ObjectNode body = MAPPER.createObjectNode();
        body.set("spec", spec);
        body.putObject("brokerConfig")
            .put("kafkaBootstrapServers", kafka.getBootstrapServers())
            .put("publishOnLoad", true)
            .put("consume", true)
            .put("kafkaGroupId", "no-auto-create-subscriber-group");
        return MAPPER.writeValueAsString(body);
    }

    private static String consumeOne(String topic) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "no-auto-create-verify-group");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(Collections.singletonList(topic));
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30);
            while (System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.topic().equals(topic)) {
                        return record.value();
                    }
                }
            }
        }
        return null;
    }

    private JsonNode awaitRecordedMessages(int count, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        JsonNode status = controlPlane.status();
        while (System.currentTimeMillis() < deadline) {
            status = controlPlane.status();
            if (status.get("recordedMessages").size() >= count) {
                return status;
            }
            Thread.sleep(250);
        }
        return status;
    }
}
