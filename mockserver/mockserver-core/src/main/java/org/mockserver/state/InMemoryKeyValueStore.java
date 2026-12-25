package org.mockserver.state;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * General-purpose in-memory {@link KeyValueStore} backed by a
 * {@code ConcurrentHashMap}. Suitable for scenario states, CRUD entities,
 * and any unordered KV needs. NOT used for expectations (which need
 * {@link InMemoryExpectationKeyValueStore} for ordering/eviction).
 *
 * @param <V> the value type
 */
public class InMemoryKeyValueStore<V> implements KeyValueStore<V> {

    private final ConcurrentHashMap<String, VersionedEntry<V>> map = new ConcurrentHashMap<>();
    private final List<InvalidationListener> listeners = new CopyOnWriteArrayList<>();

    @Override
    public Optional<Versioned<V>> get(String key) {
        VersionedEntry<V> entry = map.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        return Optional.of(new Versioned<>(entry.value, entry.version.get()));
    }

    @Override
    public long put(String key, V value) {
        while (true) {
            VersionedEntry<V> existing = map.get(key);
            if (existing == null) {
                if (map.putIfAbsent(key, new VersionedEntry<>(value)) == null) {
                    fireChanged(key);
                    return 1L;
                }
                continue;
            }
            long ver;
            // Under the entry lock, as compareAndSet and compareAndRemove are, so a concurrent
            // compareAndRemove can not detach the entry this update lands in; retry if it already has.
            synchronized (existing) {
                if (map.get(key) != existing) {
                    continue;
                }
                existing.value = value;
                ver = existing.version.incrementAndGet();
            }
            fireChanged(key);
            return ver;
        }
    }

    @Override
    public Optional<Versioned<V>> putIfAbsent(String key, V value) {
        VersionedEntry<V> newEntry = new VersionedEntry<>(value);
        VersionedEntry<V> existing = map.putIfAbsent(key, newEntry);
        if (existing != null) {
            // Key already existed — return the existing value without modification
            return Optional.of(new Versioned<>(existing.value, existing.version.get()));
        }
        // Successfully created the entry
        fireChanged(key);
        return Optional.empty();
    }

    @Override
    public boolean compareAndSet(String key, long expectedVersion, V value) {
        VersionedEntry<V> entry = map.get(key);
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            // Identity guard: a concurrent remove+put can swap a fresh entry in
            // under the same key while we hold the lock on the OLD entry object
            // (synchronized on a stale entry gives no mutual exclusion against
            // the new one). Detect the swap and fail so the caller retries.
            if (map.get(key) != entry) {
                return false;
            }
            if (entry.version.get() != expectedVersion) {
                return false;
            }
            entry.value = value;
            entry.version.incrementAndGet();
        }
        fireChanged(key);
        return true;
    }

    @Override
    public boolean compareAndRemove(String key, long expectedVersion) {
        VersionedEntry<V> entry = map.get(key);
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            // A concurrent remove+put can swap a fresh entry under this key while we
            // hold the lock on the stale one; detect that and fail (symmetric with
            // compareAndSet) rather than report success for a no-op remove.
            if (map.get(key) != entry) {
                return false;
            }
            if (entry.version.get() != expectedVersion) {
                return false;
            }
            // Identity-conditional remove: an unconditional key-only remove could
            // delete a DIFFERENT (valid) entry swapped in by a concurrent
            // remove+put. VersionedEntry has no equals override, so remove(key,
            // entry) compares by reference identity — exactly what we want.
            map.remove(key, entry);
        }
        fireChanged(key);
        return true;
    }

    @Override
    public boolean remove(String key) {
        boolean removed = map.remove(key) != null;
        if (removed) {
            fireChanged(key);
        }
        return removed;
    }

    @Override
    public Stream<Entry<V>> entries() {
        return map.entrySet().stream().map(e -> {
            VersionedEntry<V> ve = e.getValue();
            return new Entry<>(e.getKey(), new Versioned<>(ve.value, ve.version.get()));
        });
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public void clear() {
        map.clear();
        fireCleared();
    }

    @Override
    public void addInvalidationListener(InvalidationListener listener) {
        listeners.add(listener);
    }

    private void fireChanged(String key) {
        for (InvalidationListener listener : listeners) {
            listener.onChanged(key);
        }
    }

    private void fireCleared() {
        for (InvalidationListener listener : listeners) {
            listener.onCleared();
        }
    }

    private static final class VersionedEntry<V> {
        volatile V value;
        final AtomicLong version;

        VersionedEntry(V value) {
            this.value = value;
            this.version = new AtomicLong(1L);
        }
    }
}
