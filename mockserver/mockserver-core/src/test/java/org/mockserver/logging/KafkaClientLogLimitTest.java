package org.mockserver.logging;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

/**
 * The Kafka client can log a line per retry, naming every topic it waits for, for as long as a problem lasts; MockServer
 * caps the length and number of those lines it writes, and writes only the client's warnings by default.
 */
public class KafkaClientLogLimitTest {

    private static final String KAFKA_LOGGER = "org.apache.kafka.clients.NetworkClient";

    private final AtomicLong now = new AtomicLong(1_000);
    private final KafkaClientLogLimit limit = new KafkaClientLogLimit(now::get);

    @Test
    public void shouldWriteAtMostTheMaximumKafkaLinesEachMinuteThenSayTheRestAreCounted() {
        List<LogRecord> written = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            written.addAll(limit.admit(kafka("retry " + i)));
        }

        assertThat(written.size(), is(KafkaClientLogLimit.MAX_LINES_PER_MINUTE + 1));
        assertThat(written.get(0).getMessage(), is("retry 0"));
        assertThat(written.get(KafkaClientLogLimit.MAX_LINES_PER_MINUTE).getMessage(),
            containsString("the rest of this minute's are counted, not written"));
    }

    @Test
    public void shouldCountTheLinesNotWrittenWhenTheNextMinuteStarts() {
        for (int i = 0; i < 100; i++) {
            limit.admit(kafka("retry " + i));
        }
        now.addAndGet(TimeUnit.MINUTES.toNanos(1));

        List<LogRecord> next = limit.admit(kafka("after"));

        assertThat(next.size(), is(2));
        assertThat(next.get(0).getMessage(), is((100 - KafkaClientLogLimit.MAX_LINES_PER_MINUTE) + " more Kafka client log"
            + " lines were not written after the limit of " + KafkaClientLogLimit.MAX_LINES_PER_MINUTE + " lines a minute was last reached"));
        assertThat(next.get(1).getMessage(), is("after"));
        for (int i = 1; i < KafkaClientLogLimit.MAX_LINES_PER_MINUTE; i++) {
            assertThat(limit.admit(kafka("more " + i)).size(), is(1));
        }
    }

    @Test
    public void shouldCutALongKafkaLineAndKeepItsLoggerLevelAndThrowable() {
        RuntimeException thrown = new RuntimeException("cause");
        LogRecord record = kafka("{" + "t".repeat(249) + "=UNKNOWN_TOPIC_OR_PARTITION, ".repeat(1_000) + "}");
        record.setThrown(thrown);

        LogRecord line = limit.admit(record).get(0);

        assertThat(line.getMessage().length(), lessThan(KafkaClientLogLimit.MAX_MESSAGE_LENGTH + 30));
        assertThat(line.getMessage(), containsString("...(" + record.getMessage().length() + " chars)"));
        assertThat(line.getLoggerName(), is(KAFKA_LOGGER));
        assertThat(line.getLevel(), is(Level.WARNING));
        assertThat(line.getThrown(), sameInstance(thrown));
    }

    @Test
    public void shouldCutAKafkaLineOnceItsParametersAreFilledIn() {
        LogRecord record = kafka("{0}");
        record.setParameters(new Object[]{"p".repeat(10_000)});

        LogRecord line = limit.admit(record).get(0);

        assertThat(new SimpleFormatter().formatMessage(line).length(), lessThan(KafkaClientLogLimit.MAX_MESSAGE_LENGTH + 30));
        assertThat(line.getMessage(), is("p".repeat(KafkaClientLogLimit.MAX_MESSAGE_LENGTH) + "...(10000 chars)"));
        assertThat(line.getParameters(), is(nullValue()));
    }

    @Test
    public void shouldRecogniseTheKafkaClientAndTheClientRelocatedIntoTheNoDependenciesJar() {
        assertThat(KafkaClientLogLimit.isKafkaClient(kafka("x")), is(true));
        LogRecord relocated = kafka("x");
        relocated.setLoggerName("shaded_package.org.apache.kafka.clients.producer.KafkaProducer");
        assertThat(KafkaClientLogLimit.isKafkaClient(relocated), is(true));
        LogRecord mockServer = kafka("x");
        mockServer.setLoggerName("org.mockserver.async.publish.KafkaMessagePublisher");
        assertThat(KafkaClientLogLimit.isKafkaClient(mockServer), is(false));
        LogRecord unnamed = kafka("x");
        unnamed.setLoggerName(null);
        assertThat(KafkaClientLogLimit.isKafkaClient(unnamed), is(false));
    }

    @Test
    public void shouldLimitOnlyKafkaClientLinesOnTheConsole() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StandardOutConsoleHandler handler = new StandardOutConsoleHandler(out);
        handler.setFormatter(new MockServerLogFormatter());
        for (int i = 0; i < 200; i++) {
            handler.publish(kafka("kafka line " + i));
            LogRecord own = new LogRecord(Level.INFO, "mockserver line " + i);
            own.setLoggerName("org.mockserver.log.MockServerEventLog");
            handler.publish(own);
        }

        String written = out.toString(StandardCharsets.UTF_8);
        assertThat(count(written, "mockserver line "), is(200));
        assertThat(count(written, "kafka line "), is(KafkaClientLogLimit.MAX_LINES_PER_MINUTE));
        assertThat(count(written, "counted, not written"), is(1));
    }

    @Test
    public void shouldWriteOnlyKafkaClientWarningsUnlessMockServerLogsAtDebugOrTrace() throws IOException {
        for (String level : new String[]{"INFO", "WARNING", "SEVERE", "OFF"}) {
            Properties configuration = configuration(level);
            assertThat(level, configuration.getProperty("org.apache.kafka.level"), is("WARNING"));
            assertThat(level, configuration.getProperty("shaded_package.org.apache.kafka.level"), is("WARNING"));
        }
        for (String level : new String[]{"FINE", "FINEST"}) {
            assertThat(level, configuration(level).getProperty("org.apache.kafka.level"), is("INFO"));
            assertThat(level, configuration(level).getProperty("shaded_package.org.apache.kafka.level"), is("INFO"));
        }
        assertThat(configuration("INFO").getProperty("org.mockserver.level"), is("INFO"));
        assertThat(configuration("INFO").getProperty("io.netty.level"), is("WARNING"));
    }

    private static Properties configuration(String level) throws IOException {
        Properties properties = new Properties();
        properties.load(new ByteArrayInputStream(MockServerLogger.javaLoggingConfiguration(level, true, false).getBytes(StandardCharsets.UTF_8)));
        return properties;
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            count++;
        }
        return count;
    }

    private static LogRecord kafka(String message) {
        LogRecord record = new LogRecord(Level.WARNING, message);
        record.setLoggerName(KAFKA_LOGGER);
        return record;
    }
}
