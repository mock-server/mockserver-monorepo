package org.mockserver.logging;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;

/**
 * Caps what the Kafka client writes to MockServer's console: each line is cut to {@link #MAX_MESSAGE_LENGTH} and at
 * most {@link #MAX_LINES_PER_MINUTE} are written each minute, the rest counted in one line the next minute. The client
 * can log once per retry, naming every topic it is waiting for, for as long as a problem lasts.
 */
final class KafkaClientLogLimit {

    // the second prefix is the client relocated into the no-dependencies jar
    private static final String KAFKA_LOGGERS = "org.apache.kafka.";
    private static final String RELOCATED_KAFKA_LOGGERS = "shaded_package.org.apache.kafka.";
    static final int MAX_MESSAGE_LENGTH = 1000;
    static final int MAX_LINES_PER_MINUTE = 20;
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private static final Formatter MESSAGE = new Formatter() {
        @Override
        public String format(LogRecord record) {
            return formatMessage(record);
        }
    };

    private final LongSupplier nanoTime;
    private boolean started;
    private long minuteStart;
    private int written;
    private long notWritten;

    KafkaClientLogLimit(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    static boolean isKafkaClient(LogRecord record) {
        String name = record.getLoggerName();
        return name != null && (name.startsWith(KAFKA_LOGGERS) || name.startsWith(RELOCATED_KAFKA_LOGGERS));
    }

    /** The lines to write in place of {@code record}, a line from the Kafka client: none, one or two. */
    synchronized List<LogRecord> admit(LogRecord record) {
        long now = nanoTime.getAsLong();
        LogRecord count = null;
        if (!started || now - minuteStart >= MINUTE) {
            if (notWritten > 0) {
                count = line(Level.WARNING, notWritten + " more Kafka client log lines were not written after the limit"
                    + " of " + MAX_LINES_PER_MINUTE + " lines a minute was last reached");
            }
            started = true;
            minuteStart = now;
            written = 0;
            notWritten = 0;
        }
        if (written < MAX_LINES_PER_MINUTE) {
            written++;
            return count == null ? List.of(cut(record)) : List.of(count, cut(record));
        }
        if (notWritten++ == 0) {
            return List.of(line(Level.WARNING, "the Kafka client wrote " + MAX_LINES_PER_MINUTE + " log lines within a"
                + " minute; the rest of this minute's are counted, not written"));
        }
        return List.of();
    }

    private static LogRecord cut(LogRecord record) {
        String message = MESSAGE.formatMessage(record);
        if (message == null || message.length() <= MAX_MESSAGE_LENGTH) {
            return record;
        }
        LogRecord copy = new LogRecord(record.getLevel(),
            message.substring(0, MAX_MESSAGE_LENGTH) + "...(" + message.length() + " chars)");
        copy.setLoggerName(record.getLoggerName());
        copy.setInstant(record.getInstant());
        copy.setThrown(record.getThrown());
        copy.setSequenceNumber(record.getSequenceNumber());
        copy.setSourceClassName(record.getSourceClassName());
        copy.setSourceMethodName(record.getSourceMethodName());
        copy.setLongThreadID(record.getLongThreadID());
        return copy;
    }

    private static LogRecord line(Level level, String message) {
        LogRecord line = new LogRecord(level, message);
        line.setLoggerName(KafkaClientLogLimit.class.getName());
        return line;
    }
}
