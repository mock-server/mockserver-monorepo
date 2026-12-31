package org.mockserver.cache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongBiFunction;
import java.util.function.ToLongFunction;

/**
 * A least-recently-used cache bounded by the total weight of its entries as well as by their number, for
 * values whose size varies widely: a few heavy entries cannot hold much more memory than the budget. An
 * entry heavier than the whole budget is never cached, unless the cache keeps recently used entries: then
 * no entry read within {@code ttlInMillis} is evicted for its weight, only entries idle for longer, and the
 * cache is told once for each key added while it is over its budget. Each entry expires {@code ttlInMillis}
 * after it was last read. A failed computation caches nothing, and only one caller at a time computes a key.
 */
public class WeightedLRUCache<K, V> {

    private static final Set<WeightedLRUCache<?, ?>> ALL_CACHES = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    // the removal of each entry this thread added inside discardingWhatIsAddedIfItFails, while it runs
    private static final ThreadLocal<List<Runnable>> ADDED = new ThreadLocal<>();
    private static final int MAX_WARNED_KEYS = 4_096;

    private final int maxEntries;
    private final LongSupplier maxWeight;
    private final long ttlInMillis;
    private final ToLongBiFunction<? super K, ? super V> weigher;
    private final boolean keepsRecentlyUsed;
    private final OverBudget<? super K> overBudget;
    private final LongSupplier clock;
    // access order, so iteration starts at the least recently used entry, which is also the first to expire
    private final LinkedHashMap<K, WeightedEntry<V>> map = new LinkedHashMap<>(16, 0.75f, true);
    private final ConcurrentHashMap<K, Computation<V>> computing = new ConcurrentHashMap<>();
    // the hashes of the keys the cache has been told about, so it is told about each key once
    private final Set<Integer> warnedKeys = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> eldest) {
            return size() > MAX_WARNED_KEYS;
        }
    });
    private long totalWeight;
    private long lastEntryId;

    /**
     * Told when a key is added while the entries read within the TTL weigh more than the budget together.
     */
    @FunctionalInterface
    public interface OverBudget<K> {
        void added(K key, long totalWeight, long maxWeight);
    }

    private static final class WeightedEntry<V> {
        private final V value;
        private final long weight;
        private final long id;
        private long expiresAtMillis;

        private WeightedEntry(V value, long weight, long id, long expiresAtMillis) {
            this.value = value;
            this.weight = weight;
            this.id = id;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private static final class Computation<V> {
        private final Thread thread = Thread.currentThread();
        private final CompletableFuture<V> result = new CompletableFuture<>();
    }

    /**
     * @param weigher the weight of an entry, worked out from its key; it must be cheap and never negative
     */
    public WeightedLRUCache(int maxEntries, long maxWeight, long ttlInMillis, ToLongFunction<? super K> weigher) {
        this(maxEntries, () -> maxWeight, ttlInMillis, (key, value) -> weigher.applyAsLong(key), false, null);
    }

    /**
     * @param maxWeight         the budget, read each time an entry is added
     * @param weigher           the weight of an entry, worked out from its key and computed value outside the cache's
     *                          lock; never negative. If it fails the entry is weighed by the length of its key's text.
     * @param keepsRecentlyUsed whether an entry read within {@code ttlInMillis} is kept whatever it weighs, so a value
     *                          in use is never computed again because others in use are heavy
     * @param overBudget        told once for each key added while a cache that keeps recently used entries is over its
     *                          budget, or {@code null}
     */
    public WeightedLRUCache(int maxEntries, LongSupplier maxWeight, long ttlInMillis, ToLongBiFunction<? super K, ? super V> weigher, boolean keepsRecentlyUsed, OverBudget<? super K> overBudget) {
        this(maxEntries, maxWeight, ttlInMillis, weigher, keepsRecentlyUsed, overBudget, System::currentTimeMillis);
    }

    // the clock, in milliseconds, is a test seam
    WeightedLRUCache(int maxEntries, LongSupplier maxWeight, long ttlInMillis, ToLongBiFunction<? super K, ? super V> weigher, boolean keepsRecentlyUsed, OverBudget<? super K> overBudget, LongSupplier clock) {
        if (maxEntries < 1 || maxWeight.getAsLong() < 1) {
            throw new IllegalArgumentException("maxEntries and maxWeight must be at least 1 but were " + maxEntries + " and " + maxWeight.getAsLong());
        }
        this.maxEntries = maxEntries;
        this.maxWeight = maxWeight;
        this.ttlInMillis = ttlInMillis;
        this.weigher = weigher;
        this.keepsRecentlyUsed = keepsRecentlyUsed;
        this.overBudget = overBudget;
        this.clock = clock;
        ALL_CACHES.add(this);
    }

    /**
     * Runs {@code work}; if it throws, each entry this thread added to any weighted cache while it ran is removed
     * again, so a request that is refused leaves nothing it computed cached. A nested call hands what it added to the
     * call around it when it completes.
     */
    public static <T> T discardingWhatIsAddedIfItFails(Supplier<T> work) {
        List<Runnable> outer = ADDED.get();
        List<Runnable> added = new ArrayList<>();
        ADDED.set(added);
        boolean completed = false;
        try {
            T result = work.get();
            completed = true;
            return result;
        } finally {
            if (outer != null) {
                ADDED.set(outer);
            } else {
                ADDED.remove();
            }
            if (!completed) {
                added.forEach(Runnable::run);
            } else if (outer != null) {
                outer.addAll(added);
            }
        }
    }

    /** Forgets every entry of every weighted cache, as {@link LRUCache#clearAllCaches()} does for its caches. */
    static void clearAllCaches() {
        List<WeightedLRUCache<?, ?>> caches;
        synchronized (ALL_CACHES) {
            caches = new ArrayList<>(ALL_CACHES);
        }
        caches.forEach(cache -> cache.deleteIf(key -> true));
    }

    /**
     * The cached value for {@code key}, or else the value {@code mappingFunction} computes, which is cached if it
     * fits. The computation runs outside the cache's lock, so a slow one never blocks other lookups; a caller that
     * asks for a key another caller is computing waits for that value, and computes it itself if that computation
     * fails.
     */
    public V getOrCompute(K key, Function<? super K, ? extends V> mappingFunction) {
        // a String's hash is cached once computed, so a long key is hashed here rather than while holding the lock
        key.hashCode();
        while (true) {
            V cached = get(key);
            if (cached != null) {
                return cached;
            }
            Computation<V> computation = new Computation<>();
            Computation<V> running = computing.putIfAbsent(key, computation);
            if (running == null) {
                return compute(key, mappingFunction, computation);
            }
            if (running.thread == Thread.currentThread()) {
                // asked again while computing it, so waiting would never end
                return mappingFunction.apply(key);
            }
            try {
                return running.result.join();
            } catch (CompletionException failed) {
                // that caller's computation failed, so this one tries
            }
        }
    }

    private V compute(K key, Function<? super K, ? extends V> mappingFunction, Computation<V> computation) {
        V value = null;
        try {
            V computed = mappingFunction.apply(key);
            value = computed != null ? putIfAbsent(key, computed, weigh(key, computed)) : null;
            return value;
        } catch (RuntimeException | Error failure) {
            computation.result.completeExceptionally(failure);
            throw failure;
        } finally {
            computing.remove(key, computation);
            computation.result.complete(value);
        }
    }

    private long weigh(K key, V value) {
        try {
            return weigher.applyAsLong(key, value);
        } catch (VirtualMachineError error) {
            throw error;
        } catch (RuntimeException | Error failure) {
            // the value was computed, so a failure to weigh it must not fail the caller
            return String.valueOf(key).length();
        }
    }

    public synchronized V get(K key) {
        WeightedEntry<V> entry = map.get(key);
        if (entry == null) {
            return null;
        }
        long now = clock.getAsLong();
        if (entry.expiresAtMillis <= now) {
            remove(key);
            return null;
        }
        entry.expiresAtMillis = now + ttlInMillis;
        return entry.value;
    }

    private V putIfAbsent(K key, V value, long weight) {
        long overBudgetWeight;
        long budget = maxWeight();
        synchronized (this) {
            V existing = get(key);
            if (existing != null) {
                return existing;
            }
            if (weight > budget && !keepsRecentlyUsed) {
                return value;
            }
            long now = clock.getAsLong();
            long id = ++lastEntryId;
            WeightedEntry<V> added = new WeightedEntry<>(value, weight, id, now + ttlInMillis);
            map.put(key, added);
            totalWeight += weight;
            Iterator<Map.Entry<K, WeightedEntry<V>>> leastRecentlyUsed = map.entrySet().iterator();
            while ((totalWeight > budget || map.size() > maxEntries) && leastRecentlyUsed.hasNext()) {
                WeightedEntry<V> evicted = leastRecentlyUsed.next().getValue();
                if (evicted == added || (keepsRecentlyUsed && map.size() <= maxEntries && evicted.expiresAtMillis > now)) {
                    // every entry after it was read more recently, so is kept too
                    break;
                }
                totalWeight -= evicted.weight;
                leastRecentlyUsed.remove();
            }
            List<Runnable> addedByThisThread = ADDED.get();
            if (addedByThisThread != null) {
                // the id, not the entry, so a value evicted meanwhile is not kept reachable until the work ends
                addedByThisThread.add(() -> removeIfStill(key, id));
            }
            overBudgetWeight = totalWeight > budget && overBudget != null && warnedKeys.add(key.hashCode()) ? totalWeight : -1;
        }
        if (overBudgetWeight >= 0) {
            overBudget.added(key, overBudgetWeight, budget);
        }
        return value;
    }

    private synchronized void removeIfStill(K key, long id) {
        WeightedEntry<V> entry = map.get(key);
        if (entry != null && entry.id == id) {
            remove(key);
        }
    }

    /**
     * @return the budget now, at least 1
     */
    public long maxWeight() {
        return Math.max(1, maxWeight.getAsLong());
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

    public synchronized boolean containsKeyMatching(Predicate<? super K> matches) {
        for (K key : map.keySet()) {
            if (matches.test(key)) {
                return true;
            }
        }
        return false;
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
