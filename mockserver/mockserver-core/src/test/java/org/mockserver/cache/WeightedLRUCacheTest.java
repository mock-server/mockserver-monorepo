package org.mockserver.cache;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;

public class WeightedLRUCacheTest {

    private static WeightedLRUCache<String, String> cache(int maxEntries, long maxWeight) {
        return new WeightedLRUCache<>(maxEntries, maxWeight, MINUTES.toMillis(10), String::length);
    }

    private static String computed(WeightedLRUCache<String, String> cache, String key) {
        return cache.getOrCompute(key, k -> "value of " + k);
    }

    @Test
    public void shouldReturnTheCachedValueWithoutComputingAgain() {
        WeightedLRUCache<String, String> cache = cache(10, 100);
        AtomicInteger computations = new AtomicInteger();

        String first = cache.getOrCompute("key", k -> "value " + computations.incrementAndGet());
        String second = cache.getOrCompute("key", k -> "value " + computations.incrementAndGet());

        assertThat(first, is("value 1"));
        assertThat(second, is("value 1"));
        assertThat(computations.get(), is(1));
    }

    @Test
    public void shouldEvictTheLeastRecentlyUsedEntriesOnceTheWeightBudgetIsPassed() {
        WeightedLRUCache<String, String> cache = cache(10, 10);
        computed(cache, "aaaa");
        computed(cache, "bbbb");
        // reading aaaa makes bbbb the least recently used
        computed(cache, "aaaa");

        computed(cache, "cccc");

        assertThat(cache.get("bbbb"), nullValue());
        assertThat(cache.get("aaaa"), is("value of aaaa"));
        assertThat(cache.get("cccc"), is("value of cccc"));
        assertThat(cache.totalWeight(), is(8L));
    }

    @Test
    public void shouldEvictSeveralLightEntriesToMakeRoomForAHeavyOne() {
        WeightedLRUCache<String, String> cache = cache(10, 10);
        computed(cache, "a");
        computed(cache, "b");
        computed(cache, "c");
        computed(cache, "d");

        computed(cache, "eeeeeeeee");

        assertThat(cache.get("a"), nullValue());
        assertThat(cache.get("b"), nullValue());
        assertThat(cache.get("c"), nullValue());
        assertThat(cache.get("d"), is("value of d"));
        assertThat(cache.get("eeeeeeeee"), is("value of eeeeeeeee"));
        assertThat(cache.totalWeight(), is(10L));
    }

    @Test
    public void shouldNotCacheAnEntryHeavierThanTheWholeBudget() {
        WeightedLRUCache<String, String> cache = cache(10, 10);
        computed(cache, "light");

        String value = computed(cache, "much too heavy");

        assertThat(value, is("value of much too heavy"));
        assertThat(cache.get("much too heavy"), nullValue());
        assertThat(cache.get("light"), is("value of light"));
        assertThat(cache.totalWeight(), is(5L));
    }

    @Test
    public void shouldEvictByCountWhenEntriesAreLight() {
        WeightedLRUCache<String, String> cache = cache(2, 100);
        computed(cache, "a");
        computed(cache, "b");

        computed(cache, "c");

        assertThat(cache.get("a"), nullValue());
        assertThat(cache.size(), is(2));
        assertThat(cache.totalWeight(), is(2L));
    }

    @Test
    public void shouldCacheNothingWhenTheComputationFails() {
        WeightedLRUCache<String, String> cache = cache(10, 100);

        assertThrows(IllegalArgumentException.class, () -> cache.getOrCompute("key", k -> {
            throw new IllegalArgumentException("rejected");
        }));

        assertThat(cache.size(), is(0));
        assertThat(cache.totalWeight(), is(0L));
    }

    @Test
    public void shouldExpireEntriesNotReadWithinTheTimeToLive() throws InterruptedException {
        WeightedLRUCache<String, String> cache = new WeightedLRUCache<>(10, 100, 50, String::length);
        computed(cache, "key");

        Thread.sleep(120);

        assertThat(cache.get("key"), nullValue());
        assertThat(cache.totalWeight(), is(0L));
    }

    @Test
    public void shouldDeleteMatchingEntriesAndTheirWeight() {
        WeightedLRUCache<String, String> cache = cache(10, 100);
        computed(cache, "keep");
        computed(cache, "drop one");
        computed(cache, "drop two");

        cache.deleteIf(key -> key.startsWith("drop"));

        assertThat(cache.size(), is(1));
        assertThat(cache.get("keep"), is("value of keep"));
        assertThat(cache.totalWeight(), is(4L));
    }

    @Test
    public void shouldRejectAnEmptyBudget() {
        assertThrows(IllegalArgumentException.class, () -> cache(0, 10));
        assertThrows(IllegalArgumentException.class, () -> cache(10, 0));
    }
}
