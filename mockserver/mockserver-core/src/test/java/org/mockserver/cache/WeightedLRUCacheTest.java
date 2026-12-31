package org.mockserver.cache;

import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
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

    private static WeightedLRUCache<String, String> valueWeighedCache(int maxEntries, long maxWeight) {
        return valueWeighedCache(maxEntries, maxWeight, MINUTES.toMillis(10), null);
    }

    private static WeightedLRUCache<String, String> valueWeighedCache(int maxEntries, long maxWeight, long ttlInMillis, WeightedLRUCache.OverBudget<String> overBudget) {
        return new WeightedLRUCache<>(maxEntries, () -> maxWeight, ttlInMillis, (key, value) -> value.length(), true, overBudget);
    }

    @Test
    public void shouldWeighAnEntryByItsValue() {
        WeightedLRUCache<String, String> cache = valueWeighedCache(10, 100);

        cache.getOrCompute("k", key -> "a value of twenty ch");

        assertThat(cache.totalWeight(), is(20L));
    }

    @Test
    public void shouldKeepEveryEntryReadWithinTheTtlWhateverTheyWeighTogether() {
        WeightedLRUCache<String, String> cache = valueWeighedCache(10, 10);
        AtomicInteger computations = new AtomicInteger();
        String light = cache.getOrCompute("light", key -> "1234" + computations.incrementAndGet());

        String heavy = cache.getOrCompute("heavy", key -> "much too heavy" + computations.incrementAndGet());

        // then: both are over the budget together, and neither is computed again
        assertThat(cache.totalWeight(), is(20L));
        assertThat(cache.getOrCompute("light", key -> "computed again"), sameInstance(light));
        assertThat(cache.getOrCompute("heavy", key -> "computed again"), sameInstance(heavy));
        assertThat(cache.getOrCompute("next", key -> "5678"), is("5678"));
        assertThat(cache.size(), is(3));
        assertThat(computations.get(), is(2));
    }

    @Test
    public void shouldEvictOnlyEntriesIdleForLongerThanTheTtlToKeepWithinTheBudget() {
        AtomicLong now = new AtomicLong(1_000_000);
        WeightedLRUCache<String, String> cache = new WeightedLRUCache<>(10, () -> 10L, 2_000, (key, value) -> value.length(), true, null, now::get);
        cache.getOrCompute("idle", key -> "123456");
        cache.getOrCompute("used", key -> "abc");
        now.addAndGet(1_200);
        cache.get("used");
        now.addAndGet(1_200);

        // when: an entry is added past the budget, once "idle" was last read longer ago than the TTL
        cache.getOrCompute("added", key -> "7890");

        // then: only the idle entry is evicted
        assertThat(cache.size(), is(2));
        assertThat(cache.totalWeight(), is(7L));
        assertThat(cache.get("used"), is("abc"));
        assertThat(cache.get("added"), is("7890"));
    }

    @Test
    public void shouldStillEvictTheLeastRecentlyUsedEntryPastTheMaximumNumberOfEntries() {
        WeightedLRUCache<String, String> cache = valueWeighedCache(2, 100);
        cache.getOrCompute("first", key -> "1");
        cache.getOrCompute("second", key -> "2");

        cache.getOrCompute("third", key -> "3");

        assertThat(cache.get("first"), nullValue());
        assertThat(cache.size(), is(2));
    }

    @Test
    public void shouldBeToldOnceForEachKeyAddedWhileOverTheBudget() {
        List<String> told = new CopyOnWriteArrayList<>();
        WeightedLRUCache<String, String> cache = valueWeighedCache(10, 10, MINUTES.toMillis(10), (key, totalWeight, maxWeight) -> told.add(key + " " + totalWeight + "/" + maxWeight));
        cache.getOrCompute("light", key -> "1234");
        assertThat(told, empty());

        cache.getOrCompute("heavy", key -> "much too heavy");
        cache.getOrCompute("heavy", key -> "read, not added");
        cache.deleteIf("heavy"::equals);
        cache.getOrCompute("heavy", key -> "much too heavy");
        cache.getOrCompute("next", key -> "5678");

        assertThat(told, contains("heavy 18/10", "next 22/10"));
    }

    @Test
    public void shouldBeToldOfAKeyAddedOverTheBudgetThatWasFirstAddedWithinIt() {
        List<String> told = new CopyOnWriteArrayList<>();
        WeightedLRUCache<String, String> cache = valueWeighedCache(10, 10, MINUTES.toMillis(10), (key, totalWeight, maxWeight) -> told.add(key + " " + totalWeight + "/" + maxWeight));
        cache.getOrCompute("light", key -> "1234");
        cache.getOrCompute("filler", key -> "12345678");
        cache.deleteIf("light"::equals);

        cache.getOrCompute("light", key -> "1234");

        assertThat(told, contains("filler 12/10", "light 12/10"));
    }

    @Test
    public void shouldNotBeToldWhileWithinTheBudget() {
        List<String> told = new CopyOnWriteArrayList<>();
        WeightedLRUCache<String, String> cache = valueWeighedCache(10, 10, MINUTES.toMillis(10), (key, totalWeight, maxWeight) -> told.add(key));

        cache.getOrCompute("one", key -> "12345");
        cache.getOrCompute("two", key -> "67890");

        assertThat(told, empty());
    }

    @Test
    public void shouldWeighAnEntryByItsKeyWhenItsWeigherFails() {
        WeightedLRUCache<String, String> cache = new WeightedLRUCache<>(10, () -> 100L, MINUTES.toMillis(10), (key, value) -> {
            throw new NoClassDefFoundError("weigher");
        }, true, null);

        // then: the computed value is still returned and cached, weighed by its key's length
        assertThat(cache.getOrCompute("a key", key -> "value"), is("value"));
        assertThat(cache.get("a key"), is("value"));
        assertThat(cache.totalWeight(), is(5L));
    }

    @Test
    public void shouldNotHideAVirtualMachineErrorThrownWhileWeighing() {
        WeightedLRUCache<String, String> cache = new WeightedLRUCache<>(10, () -> 100L, MINUTES.toMillis(10), (key, value) -> {
            throw new StackOverflowError("weigher");
        }, true, null);

        assertThrows(StackOverflowError.class, () -> cache.getOrCompute("a key", key -> "value"));
    }

    @Test
    public void shouldNotKeepAnEntryEvictedWhileWorkRunsReachableUntilTheWorkEnds() {
        WeightedLRUCache<String, Object> cache = new WeightedLRUCache<>(1, () -> 100L, MINUTES.toMillis(10), (key, value) -> 1, false, null);

        boolean collected = WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
            WeakReference<Object> evicted = new WeakReference<>(cache.getOrCompute("evicted", key -> new byte[1024]));
            cache.getOrCompute("kept", key -> new byte[1024]);
            for (int attempt = 0; attempt < 20 && evicted.get() != null; attempt++) {
                System.gc();
                sleep(25);
            }
            return evicted.get() == null;
        });

        assertThat(collected, is(true));
    }

    @Test
    public void shouldComputeAKeyOnceForCallersAskingAtTheSameTime() throws Exception {
        WeightedLRUCache<String, Object> cache = new WeightedLRUCache<>(10, () -> 100L, MINUTES.toMillis(10), (key, value) -> 1, false, null);
        AtomicInteger computations = new AtomicInteger();
        CountDownLatch computing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            Future<Object> first = executor.submit(() -> cache.getOrCompute("key", key -> {
                computations.incrementAndGet();
                computing.countDown();
                await(release);
                return new Object();
            }));
            assertThat(computing.await(10, TimeUnit.SECONDS), is(true));
            Future<Object> second = executor.submit(() -> cache.getOrCompute("key", key -> {
                computations.incrementAndGet();
                return new Object();
            }));
            Future<Object> third = executor.submit(() -> cache.getOrCompute("key", key -> {
                computations.incrementAndGet();
                return new Object();
            }));
            // the later callers are waiting, not computing
            Thread.sleep(100);
            assertThat(computations.get(), is(1));
            release.countDown();

            Object value = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS), sameInstance(value));
            assertThat(third.get(10, TimeUnit.SECONDS), sameInstance(value));
            assertThat(computations.get(), is(1));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldComputeAKeyItselfWhenTheComputationItWaitedForFails() throws Exception {
        WeightedLRUCache<String, String> cache = cache(10, 100);
        CountDownLatch computing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> failing = executor.submit(() -> cache.getOrCompute("key", key -> {
                computing.countDown();
                await(release);
                throw new IllegalArgumentException("rejected");
            }));
            assertThat(computing.await(10, TimeUnit.SECONDS), is(true));
            Future<String> waiting = executor.submit(() -> cache.getOrCompute("key", key -> "computed by the waiter"));
            Thread.sleep(100);
            release.countDown();

            assertThat(waiting.get(10, TimeUnit.SECONDS), is("computed by the waiter"));
            assertThrows(Exception.class, () -> failing.get(10, TimeUnit.SECONDS));
            assertThat(cache.get("key"), is("computed by the waiter"));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldComputeAKeyAskedForAgainWhileItIsComputedWithoutWaitingForItself() {
        WeightedLRUCache<String, String> cache = cache(10, 100);

        String value = cache.getOrCompute("key", key -> "outer " + cache.getOrCompute("key", inner -> "inner"));

        assertThat(value, is("outer inner"));
    }

    @Test
    public void shouldRemoveWhatWasAddedByWorkThatFails() {
        WeightedLRUCache<String, String> cache = cache(10, 100);
        computed(cache, "before");

        assertThrows(IllegalStateException.class, () -> WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
            computed(cache, "added");
            // read, not added, so it stays
            computed(cache, "before");
            throw new IllegalStateException("refused");
        }));

        assertThat(cache.get("added"), nullValue());
        assertThat(cache.get("before"), is("value of before"));
        assertThat(cache.totalWeight(), is(6L));
    }

    @Test
    public void shouldKeepWhatWasAddedByWorkThatCompletes() {
        WeightedLRUCache<String, String> cache = cache(10, 100);

        String result = WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> computed(cache, "added"));

        assertThat(result, is("value of added"));
        assertThat(cache.get("added"), is("value of added"));
    }

    @Test
    public void shouldRemoveWhatCompletedNestedWorkAddedWhenTheWorkAroundItFails() {
        WeightedLRUCache<String, String> cache = cache(10, 100);

        assertThrows(IllegalStateException.class, () -> WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
            WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> computed(cache, "nested"));
            throw new IllegalStateException("refused");
        }));

        assertThat(cache.get("nested"), nullValue());
    }

    @Test
    public void shouldKeepWhatTheWorkAroundAddedWhenNestedWorkFails() {
        WeightedLRUCache<String, String> cache = cache(10, 100);

        WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
            computed(cache, "outer");
            try {
                WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
                    computed(cache, "nested");
                    throw new IllegalStateException("refused");
                });
            } catch (IllegalStateException expected) {
                // the nested work was refused, the work around it goes on
            }
            return null;
        });

        assertThat(cache.get("outer"), is("value of outer"));
        assertThat(cache.get("nested"), nullValue());
    }

    @Test
    public void shouldNotRemoveAnEntryAnotherCallerAddedAgainAfterTheFailedWorkAddedIt() throws Exception {
        WeightedLRUCache<String, String> cache = cache(10, 100);
        ExecutorService otherCaller = Executors.newSingleThreadExecutor();
        try {
            assertThrows(IllegalStateException.class, () -> WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
                computed(cache, "key");
                cache.deleteIf(key -> true);
                try {
                    otherCaller.submit(() -> cache.getOrCompute("key", key -> "added again")).get(10, TimeUnit.SECONDS);
                } catch (Exception failed) {
                    throw new AssertionError(failed);
                }
                throw new IllegalStateException("refused");
            }));

            assertThat(cache.get("key"), is("added again"));
        } finally {
            otherCaller.shutdownNow();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
