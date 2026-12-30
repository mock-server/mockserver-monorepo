package org.mockserver.logging;

import java.io.OutputStream;
import java.util.logging.*;

public class StandardOutConsoleHandler extends StreamHandler {

    private final KafkaClientLogLimit kafkaClientLogLimit = new KafkaClientLogLimit(System::nanoTime);

    public StandardOutConsoleHandler() {
        this(System.out);
    }

    StandardOutConsoleHandler(OutputStream out) {
        setOutputStream(out);
    }

    @Override
    public void publish(LogRecord record) {
        if (record != null && KafkaClientLogLimit.isKafkaClient(record) && isLoggable(record)) {
            for (LogRecord line : kafkaClientLogLimit.admit(record)) {
                super.publish(line);
            }
        } else {
            super.publish(record);
        }
        flush();
    }

    @Override
    public void close() {
        flush();
    }

}
