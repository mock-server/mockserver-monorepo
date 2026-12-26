package org.mockserver.cache;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * A least-recently-used cache bounded by the total weight of its entries as well as by their number, for
 * values whose size varies widely: a few heavy entries cannot hold much more memory than the budget. An
 * entry heavier than the whole budget is never cached. Each entry also expires {@code ttlInMillis} after
 * it was last read. A failed computation caches nothing.
 */
public class WeightedLRUCache<K, V> {

    private final int maxEntries;
    private final long maxWeight;
    private final long ttlInMillis;
    private final ToLongFunction<? super K> weigher;
    // access order, so iteration starts at the least recently used entry
    private final LinkedHashMap<K, WeightedEntry<V>> map = new LinkedHashMap<>(16, 0.75f, true);
    private long totalWeight;

    private static final class WeightedEntry<V> {
        private final V value;
        private final long weight;
        private long expiresAtMillis;

        private WeightedEntry(V value, long weight, long expiresAtMillis) {
            this.value = value;
            this.weight = weight;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    /**
     * @param weigher the weight of an entry, worked out from its key; it must be cheap and never negative
     */
    public WeightedLRUCache(int maxEntries, long maxWeight, long ttlInMillis, ToLongFunction<? super K> weigher) {
        if (maxEntries < 1 || maxWeight < 1) {
            throw new IllegalArgumentException("maxEntries and maxWeight must be at least 1 but were " + maxEntries + " and " + maxWeight);
        }
        this.maxEntries = maxEntries;
        this.maxWeight = maxWeight;
        this.ttlInMillis = ttlInMillis;
        this.weigher = weigher;
    }

    /**
     * The cached value for {@code key}, or else the value {@code mappingFunction} computes, which is cached if it
     * fits. The computation runs outside the cache's lock, so a slow one never blocks other lookups; when two
     * callers compute the same key at once, both get the value that was cached first.
     */
    public V getOrCompute(K key, Function<? super K, ? extends V> mappingFunction) {
        // a String's hash is cached once computed, so a long key is hashed here rather than while holding the lock
        key.hashCode();
        V cached = get(key);
        if (cached != null) {
            return cached;
        }
        V computed = mappingFunction.apply(key);
        return computed != null ? putIfAbsent(key, computed, weigher.applyAsLong(key)) : null;
    }

    public synchronized V get(K key) {
        WeightedEntry<V> entry = map.get(key);
        if (entry == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (entry.expiresAtMillis <= now) {
            remove(key);
            return null;
        }
        entry.expiresAtMillis = now + ttlInMillis;
        return entry.value;
    }

    private synchronized V putIfAbsent(K key, V value, long weight) {
        V existing = get(key);
        if (existing != null) {
            return existing;
        }
        if (weight > maxWeight) {
            return value;
        }
        map.put(key, new WeightedEntry<>(value, weight, System.currentTimeMillis() + ttlInMillis));
        totalWeight += weight;
        Iterator<Map.Entry<K, WeightedEntry<V>>> leastRecentlyUsed = map.entrySet().iterator();
        while ((totalWeight > maxWeight || map.size() > maxEntries) && leastRecentlyUsed.hasNext()) {
            totalWeight -= leastRecentlyUsed.next().getValue().weight;
            leastRecentlyUsed.remove();
        }
        return value;
    }

    public synchronized void deleteIf(Predicate<? super K> matches) {
        // not map.get inside the loop: a read reorders an access-ordered map and breaks the iteration
        Iterator<Map.Entry<K, WeightedEntry<V>>> entries = map.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<K, WeightedEntry<V>> entry = entries.next();
            if (matches.test(entry.getKey())) {
                totalWeight -= entry.getValue().weight;
                entries.remove();
            }
        }
    }

    private void remove(K key) {
        WeightedEntry<V> removed = map.remove(key);
        if (removed != null) {
            totalWeight -= removed.weight;
        }
    }

    public synchronized int size() {
        return map.size();
    }

    public synchronized long totalWeight() {
        return totalWeight;
    }
}
