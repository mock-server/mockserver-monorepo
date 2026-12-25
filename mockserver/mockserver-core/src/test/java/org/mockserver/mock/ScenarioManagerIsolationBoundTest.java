package org.mockserver.mock;

import org.junit.Before;
import org.junit.Test;
import org.mockserver.state.InMemoryKeyValueStore;
import org.mockserver.state.Versioned;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockserver.mock.ScenarioManager.MAX_ISOLATION_KEYS_PER_SCENARIO;
import static org.mockserver.mock.ScenarioManager.STARTED;

/**
 * The isolation-key cap: one scenario keeps state for at most {@link ScenarioManager#MAX_ISOLATION_KEYS_PER_SCENARIO}
 * sessions, least recently used removed first.
 */
public class ScenarioManagerIsolationBoundTest {

    private static final String SCENARIO = "conversation";

    private ScenarioManager scenarioManager;

    @Before
    public void setUp() {
        scenarioManager = new ScenarioManager();
    }

    private long statesOf(String scenarioName) {
        return scenarioManager.getAllStatesStructured().keySet().stream()
            .filter(key -> key.getScenarioName().equals(scenarioName))
            .count();
    }

    @Test
    public void shouldKeepStateForAtMostTheCappedNumberOfSessionsPerScenario() {
        int sessions = MAX_ISOLATION_KEYS_PER_SCENARIO + 100;
        for (int i = 0; i < sessions; i++) {
            assertThat(scenarioManager.matchesAndTransition(SCENARIO, "session-" + i, STARTED, "Turn2"), is(true));
        }

        assertThat(statesOf(SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO));
        assertThat(scenarioManager.getState(SCENARIO, "session-0"), is(STARTED));
        assertThat(scenarioManager.getState(SCENARIO, "session-" + (sessions - 1)), is("Turn2"));
    }

    @Test
    public void shouldKeepARecentlyReadSessionAndRemoveTheLeastRecentlyUsed() {
        scenarioManager.setState(SCENARIO, "session-0", "Done");
        for (int i = 1; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            scenarioManager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        assertThat(scenarioManager.getState(SCENARIO, "session-0"), is("Done"));

        scenarioManager.transitionState(SCENARIO, "session-new", "Turn2");

        assertThat(scenarioManager.getState(SCENARIO, "session-0"), is("Done"));
        assertThat(scenarioManager.getState(SCENARIO, "session-1"), is(STARTED));
        assertThat(statesOf(SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO));
    }

    @Test
    public void shouldCapEachScenarioSeparatelyAndLeaveUnisolatedStateAlone() {
        scenarioManager.setState(SCENARIO, "Shared");
        scenarioManager.setState("other", "session-0", "Kept");
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO + 10; i++) {
            scenarioManager.setState(SCENARIO, "session-" + i, "Turn2");
        }

        assertThat(scenarioManager.getState(SCENARIO), is("Shared"));
        assertThat(scenarioManager.getState("other", "session-0"), is("Kept"));
        assertThat(statesOf(SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO + 1));
    }

    @Test
    public void shouldBoundTheCharactersOfTheIsolationValuesAScenarioKeeps() {
        String longValue = "v".repeat(256 * 1024);
        int sessions = 100;
        for (int i = 0; i < sessions; i++) {
            scenarioManager.setState(SCENARIO, i + longValue, "Turn2");
        }

        long characters = scenarioManager.getAllStatesStructured().keySet().stream()
            .filter(key -> key.getScenarioName().equals(SCENARIO))
            .mapToLong(key -> key.toString().length() + ScenarioManager.ISOLATION_KEY_OVERHEAD_CHARACTERS)
            .sum();
        assertThat(characters <= ScenarioManager.MAX_ISOLATION_KEY_CHARACTERS, is(true));
        assertThat(statesOf(SCENARIO) < sessions, is(true));
        assertThat(scenarioManager.getState(SCENARIO, (sessions - 1) + longValue), is("Turn2"));
        assertThat(scenarioManager.getState(SCENARIO, 0 + longValue), is(STARTED));
    }

    @Test
    public void shouldShareTheCharacterBoundAcrossEveryScenario() {
        String longValue = "v".repeat(256 * 1024);
        int scenarios = 20;
        for (int scenario = 0; scenario < scenarios; scenario++) {
            for (int session = 0; session < 10; session++) {
                scenarioManager.setState("conversation-" + scenario, session + longValue, "Turn2");
            }
        }

        long characters = scenarioManager.getAllStatesStructured().keySet().stream()
            .mapToLong(key -> key.toString().length() + ScenarioManager.ISOLATION_KEY_OVERHEAD_CHARACTERS)
            .sum();
        assertThat(characters <= ScenarioManager.MAX_ISOLATION_KEY_CHARACTERS, is(true));
        assertThat(scenarioManager.getState("conversation-" + (scenarios - 1), 9 + longValue), is("Turn2"));
        assertThat(scenarioManager.getState("conversation-0", 0 + longValue), is(STARTED));
    }

    @Test
    public void shouldKeepAStateWrittenWhileItsSessionIsBeingEvicted() {
        AtomicReference<String> writeBeforeRemove = new AtomicReference<>();
        InMemoryKeyValueStore<String> store = new InMemoryKeyValueStore<String>() {
            @Override
            public boolean compareAndRemove(String key, long expectedVersion) {
                if (key.equals(writeBeforeRemove.getAndSet(null))) {
                    put(key, "Newer");
                }
                return super.compareAndRemove(key, expectedVersion);
            }

            @Override
            public boolean remove(String key) {
                if (key.equals(writeBeforeRemove.getAndSet(null))) {
                    put(key, "Newer");
                }
                return super.remove(key);
            }
        };
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        writeBeforeRemove.set(new ScenarioManager.ScenarioKey(SCENARIO, "session-0").toString());

        manager.setState(SCENARIO, "session-new", "Turn2");

        assertThat(manager.getState(SCENARIO, "session-0"), is("Newer"));
    }

    /** Pauses the given thread inside its next get of the given key, after the read. */
    private static class PausingStore extends InMemoryKeyValueStore<String> {
        private final String pauseKey;
        private final AtomicReference<Thread> pauseIn = new AtomicReference<>();
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicBoolean resumed = new AtomicBoolean();

        private PausingStore(String pauseKey) {
            this.pauseKey = pauseKey;
        }

        @Override
        public Optional<Versioned<String>> get(String storeKey) {
            Optional<Versioned<String>> state = super.get(storeKey);
            if (storeKey.equals(pauseKey) && pauseIn.compareAndSet(Thread.currentThread(), null)) {
                paused.countDown();
                try {
                    resumed.set(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return state;
        }

        private Thread startPaused(Runnable runnable) throws InterruptedException {
            Thread thread = new Thread(runnable);
            pauseIn.set(thread);
            thread.start();
            assertThat(paused.await(10, TimeUnit.SECONDS), is(true));
            return thread;
        }

        private void resumeAndJoin(Thread thread) throws InterruptedException {
            resume.countDown();
            thread.join(10_000);
            assertThat(thread.isAlive(), is(false));
            assertThat(resumed.get(), is(true));
        }
    }

    private static long statesOf(ScenarioManager manager, String scenarioName) {
        return manager.getAllStatesStructured().keySet().stream()
            .filter(key -> key.getScenarioName().equals(scenarioName))
            .count();
    }

    @Test
    public void shouldRunOneRemovalOfASessionAtATime() throws Exception {
        PausingStore store = new PausingStore(new ScenarioManager.ScenarioKey(SCENARIO, "session-0").toString());
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        Thread evictor = store.startPaused(() -> manager.setState(SCENARIO, "session-new", "Turn2"));

        assertThat(manager.getState(SCENARIO, "session-0"), is("Turn2"));
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "later-" + i, "Turn2");
        }
        manager.setState(SCENARIO, "session-0", "Newer");
        store.resumeAndJoin(evictor);

        assertThat(manager.getState(SCENARIO, "session-0"), is("Newer"));
        assertThat(manager.isolationRemovalsInFlight(), is(0));
    }

    @Test
    public void shouldStillRemoveASessionEvictedAgainWhileItsRemovalIsInFlight() throws Exception {
        PausingStore store = new PausingStore(new ScenarioManager.ScenarioKey(SCENARIO, "session-0").toString());
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        Thread evictor = store.startPaused(() -> manager.setState(SCENARIO, "session-new", "Turn2"));

        manager.setState(SCENARIO, "session-0", "Newer");
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "later-" + i, "Turn2");
        }
        store.resumeAndJoin(evictor);

        assertThat(statesOf(manager, SCENARIO) <= MAX_ISOLATION_KEYS_PER_SCENARIO, is(true));
        assertThat(manager.getState(SCENARIO, "session-0"), is(STARTED));
        assertThat(manager.isolationRemovalsInFlight(), is(0));
    }

    @Test
    public void shouldKeepServingAndRecoverTheBoundWhenRemovingAnEvictedSessionFails() {
        AtomicBoolean failNextRemove = new AtomicBoolean();
        InMemoryKeyValueStore<String> store = new InMemoryKeyValueStore<String>() {
            @Override
            public boolean compareAndRemove(String key, long expectedVersion) {
                if (failNextRemove.getAndSet(false)) {
                    throw new IllegalStateException("remove failed");
                }
                return super.compareAndRemove(key, expectedVersion);
            }
        };
        ScenarioManager manager = new ScenarioManager(store);
        String value = "v".repeat(1024 * 1024);
        for (int i = 0; i < 15; i++) {
            manager.setState(SCENARIO, i + value, "Turn2");
        }
        failNextRemove.set(true);

        manager.setState(SCENARIO, "long" + value.repeat(5), "Turn2");
        manager.setState(SCENARIO, "short", "Turn2");

        assertThat(failNextRemove.get(), is(false));
        assertThat(manager.getState(SCENARIO, "long" + value.repeat(5)), is("Turn2"));
        assertThat(manager.isolationRemovalsInFlight(), is(0));
        long characters = manager.getAllStatesStructured().keySet().stream()
            .mapToLong(key -> key.toString().length() + ScenarioManager.ISOLATION_KEY_OVERHEAD_CHARACTERS)
            .sum();
        assertThat(characters <= ScenarioManager.MAX_ISOLATION_KEY_CHARACTERS, is(true));
    }

    @Test
    public void shouldBoundTheRemovalWorkOfEachUseWhileRemovalsKeepFailingAndRecoverAfterwards() {
        AtomicBoolean failing = new AtomicBoolean();
        AtomicInteger backendCalls = new AtomicInteger();
        InMemoryKeyValueStore<String> store = new InMemoryKeyValueStore<String>() {
            @Override
            public Optional<Versioned<String>> get(String key) {
                backendCalls.incrementAndGet();
                return super.get(key);
            }

            @Override
            public boolean compareAndRemove(String key, long expectedVersion) {
                backendCalls.incrementAndGet();
                if (failing.get()) {
                    throw new IllegalStateException("remove failed");
                }
                return super.compareAndRemove(key, expectedVersion);
            }
        };
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }

        failing.set(true);
        int sessionsWhileFailing = 3_000;
        int mostCallsWhileFailing = 0;
        for (int i = 0; i < sessionsWhileFailing; i++) {
            backendCalls.set(0);
            manager.setState(SCENARIO, "failing-" + i, "Turn2");
            mostCallsWhileFailing = Math.max(mostCallsWhileFailing, backendCalls.get());
        }
        assertThat(mostCallsWhileFailing <= 2, is(true));
        assertThat(manager.isolationRemovalsToRetry(), is(sessionsWhileFailing));

        failing.set(false);
        int mostCallsAfter = 0;
        for (int i = 0; i < sessionsWhileFailing / ScenarioManager.MAX_ISOLATION_REMOVALS_PER_USE + 10; i++) {
            backendCalls.set(0);
            manager.setState(SCENARIO, "after-" + i, "Turn2");
            mostCallsAfter = Math.max(mostCallsAfter, backendCalls.get());
        }
        assertThat(mostCallsAfter <= 2 * (ScenarioManager.MAX_ISOLATION_REMOVALS_PER_USE + 2), is(true));
        assertThat(manager.isolationRemovalsToRetry(), is(0));
        assertThat(manager.isolationRemovalsInFlight(), is(0));
        assertThat(statesOf(manager, SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO));
        assertThat(store.entries().allMatch(entry -> manager.tracksIsolationKey(entry.getKey())), is(true));
    }

    @Test
    public void shouldEndAFailedRemovalOnceSoNoOtherRemovalOfItsSessionRunsAlongside() throws Exception {
        String key = new ScenarioManager.ScenarioKey(SCENARIO, "session-0").toString();
        AtomicBoolean failNextRemove = new AtomicBoolean();
        PausingStore store = new PausingStore(key) {
            @Override
            public boolean compareAndRemove(String storeKey, long expectedVersion) {
                if (storeKey.equals(key) && failNextRemove.getAndSet(false)) {
                    throw new IllegalStateException("remove failed");
                }
                return super.compareAndRemove(storeKey, expectedVersion);
            }
        };
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        AtomicReference<Thread> other = new AtomicReference<>();
        manager.afterFailedRemoval = () -> {
            manager.afterFailedRemoval = null;
            Thread thread = new Thread(() -> manager.setState(SCENARIO, "other", "Turn2"));
            store.pauseIn.set(thread);
            other.set(thread);
            thread.start();
            long deadline = System.currentTimeMillis() + 10_000;
            while (store.paused.getCount() > 0 && thread.isAlive() && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
        };
        failNextRemove.set(true);

        manager.setState(SCENARIO, "trigger", "Turn2");
        manager.setState(SCENARIO, "next", "Turn2");
        manager.setState(SCENARIO, "session-0", "Newer");
        store.resume.countDown();
        other.get().join(10_000);

        assertThat(other.get().isAlive(), is(false));
        assertThat(manager.getState(SCENARIO, "session-0"), is("Newer"));
        assertThat(manager.isolationRemovalsInFlight(), is(0));
    }

    @Test
    public void shouldDrainFailedRemovalsThroughReadsOfExistingSessionsAlone() {
        AtomicBoolean failing = new AtomicBoolean();
        InMemoryKeyValueStore<String> store = new InMemoryKeyValueStore<String>() {
            @Override
            public boolean compareAndRemove(String key, long expectedVersion) {
                if (failing.get()) {
                    throw new IllegalStateException("remove failed");
                }
                return super.compareAndRemove(key, expectedVersion);
            }
        };
        ScenarioManager manager = new ScenarioManager(store);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            manager.setState(SCENARIO, "session-" + i, "Turn2");
        }
        failing.set(true);
        int sessionsWhileFailing = 100;
        for (int i = 0; i < sessionsWhileFailing; i++) {
            manager.setState(SCENARIO, "failing-" + i, "Turn2");
        }
        assertThat(manager.isolationRemovalsToRetry(), is(sessionsWhileFailing));

        failing.set(false);
        for (int i = 0; i < sessionsWhileFailing / ScenarioManager.MAX_ISOLATION_REMOVALS_PER_USE + 1; i++) {
            assertThat(manager.getState(SCENARIO, "failing-" + i), is("Turn2"));
        }

        assertThat(manager.isolationRemovalsToRetry(), is(0));
        assertThat(statesOf(manager, SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO));
        assertThat(store.entries().allMatch(entry -> manager.tracksIsolationKey(entry.getKey())), is(true));
    }

    @Test
    public void shouldEvictToTheCharacterBoundAtOnceForAKeyLargerThanHalfOfIt() {
        String value = "v".repeat(1024);
        for (int i = 0; i < 8_000; i++) {
            scenarioManager.setState("first", i + value, "Turn2");
            scenarioManager.setState("second", i + value, "Turn2");
        }

        scenarioManager.setState("first", "large" + "L".repeat((int) (ScenarioManager.MAX_ISOLATION_KEY_CHARACTERS / 2) + 1024), "Turn2");

        long characters = scenarioManager.getAllStatesStructured().keySet().stream()
            .mapToLong(key -> key.toString().length() + ScenarioManager.ISOLATION_KEY_OVERHEAD_CHARACTERS)
            .sum();
        assertThat(characters <= ScenarioManager.MAX_ISOLATION_KEY_CHARACTERS, is(true));
    }

    @Test
    public void shouldCountSessionsWrittenElsewhereOnceThisNodeReadsThem() {
        InMemoryKeyValueStore<String> sharedStore = new InMemoryKeyValueStore<>();
        ScenarioManager otherNode = new ScenarioManager(sharedStore);
        ScenarioManager thisNode = new ScenarioManager(sharedStore);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            otherNode.setState(SCENARIO, "session-" + i, "Turn2");
        }
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            assertThat(thisNode.getState(SCENARIO, "session-" + i), is("Turn2"));
        }

        thisNode.setState(SCENARIO, "session-new", "Turn2");

        assertThat(sharedStore.size(), is(MAX_ISOLATION_KEYS_PER_SCENARIO));
        assertThat(thisNode.getState(SCENARIO, "session-0"), is(STARTED));
    }

    @Test
    public void shouldStartCountingAgainAfterResetAndClear() {
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            scenarioManager.setState(SCENARIO, "old-" + i, "Turn2");
        }
        scenarioManager.reset();
        scenarioManager.setState(SCENARIO, "kept", "Turn2");
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO - 1; i++) {
            scenarioManager.setState(SCENARIO, "new-" + i, "Turn2");
        }
        assertThat(scenarioManager.getState(SCENARIO, "kept"), is("Turn2"));

        scenarioManager.clear(SCENARIO);
        for (int i = 0; i < MAX_ISOLATION_KEYS_PER_SCENARIO; i++) {
            scenarioManager.setState(SCENARIO, "again-" + i, "Turn2");
        }
        assertThat(scenarioManager.getState(SCENARIO, "again-0"), is("Turn2"));
        assertThat(statesOf(SCENARIO), is((long) MAX_ISOLATION_KEYS_PER_SCENARIO));
    }
}
