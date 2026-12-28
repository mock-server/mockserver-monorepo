package org.mockserver.logging;

import org.mockserver.log.model.LogEntry;

/**
 * Hands the entry being written to {@link MockServerJsonLogFormatter}, which java.util.logging calls on the writing
 * thread. Kept free of dependencies so its class initialisation cannot take part in a logging bootstrap deadlock.
 */
final class JsonLogFields {

    // true only while a JSON formatter is installed; the text path reads just this flag
    static volatile boolean formatterInstalled;

    static final ThreadLocal<LogEntry> ENTRY_BEING_WRITTEN = new ThreadLocal<>();

    private JsonLogFields() {
    }
}
