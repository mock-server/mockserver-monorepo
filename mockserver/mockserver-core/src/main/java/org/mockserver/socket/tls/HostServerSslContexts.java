package org.mockserver.socket.tls;

import io.netty.handler.ssl.SslContext;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

/**
 * The server TLS contexts of hosts that have their own certificate, keyed by normalised host name, bounded by
 * dropping the least recently used. A lookup is a map read and a timestamp write; a host's context is built at
 * most once at a time, however many handshakes for it arrive together.
 */
final class HostServerSslContexts {

    static final class Entry {
        final SslContext sslContext;
        final HostCertificate certificate;
        // the inputs the context was built from; compared by identity
        final Object inputs;
        private volatile long lastUsedNanos;

        Entry(SslContext sslContext, HostCertificate certificate, Object inputs) {
            this.sslContext = sslContext;
            this.certificate = certificate;
            this.inputs = inputs;
            this.lastUsedNanos = System.nanoTime();
        }

        void used() {
            lastUsedNanos = System.nanoTime();
        }
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Entry>> building = new ConcurrentHashMap<>();
    private final Object evictionLock = new Object();

    Entry get(String host) {
        return entries.get(host);
    }

    int size() {
        return entries.size();
    }

    void clear() {
        entries.clear();
    }

    /**
     * The valid entry for {@code host}, building it with {@code build} if there is none. A caller that arrives
     * while another builds the same host waits for, and shares, that result if it is valid for this caller too;
     * otherwise it builds again.
     *
     * @param evicted called with the number of entries dropped to stay within {@code max}, when that is not zero
     * @return the entry, or {@code null} when {@code build} returned {@code null}
     */
    Entry getOrBuild(String host, Predicate<Entry> valid, Function<String, Entry> build, int max, IntConsumer evicted) {
        while (true) {
            CompletableFuture<Entry> mine = new CompletableFuture<>();
            CompletableFuture<Entry> running = building.putIfAbsent(host, mine);
            if (running != null) {
                Entry joined = join(running);
                if (joined == null || valid.test(joined)) {
                    if (joined != null) {
                        joined.used();
                    }
                    return joined;
                }
                // built for other inputs, such as a CA that has since changed: build for this caller's
                building.remove(host, running);
                continue;
            }
            Entry entry;
            try {
                // a build that finished just before this one started has already stored its entry
                entry = entries.get(host);
                if (entry != null && valid.test(entry)) {
                    entry.used();
                } else {
                    entry = build.apply(host);
                    if (entry != null) {
                        int dropped = put(host, entry, max);
                        if (dropped > 0) {
                            evicted.accept(dropped);
                        }
                    }
                }
            } catch (RuntimeException | Error failure) {
                building.remove(host, mine);
                mine.completeExceptionally(failure);
                throw failure;
            }
            // removed before it completes, so a caller that finds the result invalid for it does not join it again
            building.remove(host, mine);
            mine.complete(entry);
            return entry;
        }
    }

    private static Entry join(CompletableFuture<Entry> running) {
        try {
            return running.join();
        } catch (CompletionException completionException) {
            Throwable cause = completionException.getCause() != null ? completionException.getCause() : completionException;
            throw cause instanceof RuntimeException ? (RuntimeException) cause : new RuntimeException(cause);
        }
    }

    private int put(String host, Entry entry, int max) {
        synchronized (evictionLock) {
            entries.put(host, entry);
            int dropped = 0;
            while (entries.size() > max) {
                String leastRecentlyUsed = leastRecentlyUsedOtherThan(entry);
                if (leastRecentlyUsed == null || entries.remove(leastRecentlyUsed) == null) {
                    break;
                }
                dropped++;
            }
            return dropped;
        }
    }

    private String leastRecentlyUsedOtherThan(Entry keep) {
        String[] oldestHost = new String[1];
        long[] oldestUsed = new long[1];
        entries.forEach((host, entry) -> {
            if (entry != keep && (oldestHost[0] == null || entry.lastUsedNanos - oldestUsed[0] < 0)) {
                oldestHost[0] = host;
                oldestUsed[0] = entry.lastUsedNanos;
            }
        });
        return oldestHost[0];
    }
}
