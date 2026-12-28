package org.mockserver.mock;

import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.TimedScenarioTransition;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.state.KeyValueStore;
import org.mockserver.state.Versioned;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.slf4j.event.Level.WARN;

public class ScenarioManager {

    public static final String STARTED = "Started";
    private static final MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(ScenarioManager.class);

    /**
     * The isolation values (sessions) one scenario keeps state for on this node, and the characters
     * the keys of every scenario's sessions may hold together. Past either bound the least recently
     * used session's state is removed, so that session starts again from {@link #STARTED}.
     */
    static final int MAX_ISOLATION_KEYS_PER_SCENARIO = 10_000;
    static final long MAX_ISOLATION_KEY_CHARACTERS = 16L * 1024 * 1024;
    static final int ISOLATION_KEY_OVERHEAD_CHARACTERS = 64;
    /** The most earlier failed removals one use of an isolated state retries. */
    static final int MAX_ISOLATION_REMOVALS_PER_USE = 8;
    private static final long REMOVAL_WARNING_INTERVAL_MILLIS = 60_000;

    /**
     * The scenario states store — either the backend's replicated
     * {@link KeyValueStore} (when a StateBackend is wired) or a
     * default in-process {@link org.mockserver.state.InMemoryKeyValueStore}.
     * <p>
     * All reads and writes go through this store, so a clustered
     * backend provides automatic cross-node state replication and
     * atomic transitions via {@link KeyValueStore#compareAndSet}.
     */
    private volatile KeyValueStore<String> scenarioStates;

    /**
     * Creates a ScenarioManager with the default in-memory KV store.
     * This preserves backward compatibility: ScenarioManager constructed
     * without arguments behaves identically to the pre-clustering version
     * (node-local ConcurrentHashMap-backed store, zero network I/O).
     */
    public ScenarioManager() {
        this(new org.mockserver.state.InMemoryKeyValueStore<>());
    }

    /**
     * Creates a ScenarioManager backed by the given {@link KeyValueStore}.
     * For single-node deployments, pass an {@link org.mockserver.state.InMemoryKeyValueStore}.
     * For clustered deployments, pass the replicated
     * {@link org.mockserver.state.StateBackend#scenarioStates()} store.
     *
     * @param scenarioStates the KV store for scenario state strings
     */
    public ScenarioManager(KeyValueStore<String> scenarioStates) {
        this.scenarioStates = Objects.requireNonNull(scenarioStates, "scenarioStates");
    }

    // The store keys of the isolated states this node has read or written.
    private final IsolationKeys isolationKeys = new IsolationKeys();
    private final AtomicLong nextRemovalWarningMillis = new AtomicLong();
    private final AtomicLong suppressedRemovalWarnings = new AtomicLong();

    /**
     * Least recently used order of the tracked keys, overall for the shared character bound and per
     * scenario for the count bound, plus the evicted keys whose removal failed, which later uses retry.
     * Only bookkeeping happens under its monitor: the caller removes the evicted keys from the store
     * after it is released. A key whose removal is in flight is not handed out again; evicting it again
     * only asks the caller already removing it to repeat its removal.
     */
    private static final class IsolationKeys {
        private final LinkedHashMap<String, String> scenarioByKey = new LinkedHashMap<>(16, 0.75f, true);
        private final Map<String, LinkedHashMap<String, Boolean>> keysByScenario = new HashMap<>();
        // evicted keys whose removal failed, oldest first; not charged, so live sessions are not evicted for them
        private final LinkedHashMap<String, String> retry = new LinkedHashMap<>();
        private final Set<String> removing = new HashSet<>();
        private final Set<String> evictedAgain = new HashSet<>();
        private long characters;

        /**
         * Records a use of {@code key} and returns the evicted keys the caller must now remove: the least
         * recently used keys past either bound, then at most {@link #MAX_ISOLATION_REMOVALS_PER_USE}
         * earlier failed removals, which a use of an already tracked key also retries.
         */
        synchronized List<String> use(String scenarioName, String key) {
            if (scenarioByKey.get(key) != null) {
                keysByScenario.get(scenarioName).get(key);
                return retry.isEmpty() ? Collections.emptyList() : retries(new ArrayList<>(MAX_ISOLATION_REMOVALS_PER_USE));
            }
            retry.remove(key);
            LinkedHashMap<String, Boolean> scenarioKeys = track(scenarioName, key);
            if (retry.isEmpty() && scenarioKeys.size() <= MAX_ISOLATION_KEYS_PER_SCENARIO && characters <= MAX_ISOLATION_KEY_CHARACTERS) {
                return Collections.emptyList();
            }
            List<String> evicted = new ArrayList<>(4);
            if (scenarioKeys.size() > MAX_ISOLATION_KEYS_PER_SCENARIO) {
                evict(scenarioKeys.keySet().iterator().next(), evicted);
            }
            while (characters > MAX_ISOLATION_KEY_CHARACTERS && scenarioByKey.size() > 1) {
                evict(scenarioByKey.keySet().iterator().next(), evicted);
            }
            return retries(evicted);
        }

        private List<String> retries(List<String> evicted) {
            Iterator<String> failed = retry.keySet().iterator();
            for (int retried = 0; retried < MAX_ISOLATION_REMOVALS_PER_USE && failed.hasNext(); retried++) {
                String retriedKey = failed.next();
                failed.remove();
                handOut(retriedKey, evicted);
            }
            return evicted;
        }

        private LinkedHashMap<String, Boolean> track(String scenarioName, String key) {
            LinkedHashMap<String, Boolean> scenarioKeys = keysByScenario.computeIfAbsent(scenarioName, name -> new LinkedHashMap<>(16, 0.75f, true));
            scenarioByKey.put(key, scenarioName);
            scenarioKeys.put(key, Boolean.TRUE);
            characters += weight(key);
            return scenarioKeys;
        }

        private void evict(String key, List<String> evicted) {
            untrack(key);
            handOut(key, evicted);
        }

        private void handOut(String key, List<String> evicted) {
            if (removing.add(key)) {
                evicted.add(key);
            } else {
                evictedAgain.add(key);
            }
        }

        /**
         * Ends one removal attempt of {@code key}. Returns true, keeping the removal in flight, when
         * the key was evicted again meanwhile and is still not tracked, so the caller must repeat it.
         */
        synchronized boolean removedOrRepeat(String key) {
            if (evictedAgain.remove(key) && !scenarioByKey.containsKey(key)) {
                return true;
            }
            removing.remove(key);
            return false;
        }

        /** Ends a removal that failed or was not attempted: the key is queued for a later use to retry. */
        synchronized void removalFailed(String key) {
            boolean inFlight = removing.remove(key);
            evictedAgain.remove(key);
            if (inFlight && !scenarioByKey.containsKey(key) && !retry.containsKey(key)) {
                retry.put(key, parseKey(key).getScenarioName());
            }
        }

        synchronized int removalsInFlight() {
            return removing.size();
        }

        synchronized int removalsToRetry() {
            return retry.size();
        }

        synchronized boolean tracks(String key) {
            return scenarioByKey.containsKey(key) || retry.containsKey(key);
        }

        private void untrack(String key) {
            String scenarioName = scenarioByKey.remove(key);
            LinkedHashMap<String, Boolean> scenarioKeys = keysByScenario.get(scenarioName);
            scenarioKeys.remove(key);
            if (scenarioKeys.isEmpty()) {
                keysByScenario.remove(scenarioName);
            }
            characters -= weight(key);
        }

        synchronized void clear(String scenarioName) {
            LinkedHashMap<String, Boolean> scenarioKeys = keysByScenario.get(scenarioName);
            if (scenarioKeys != null) {
                for (String key : new ArrayList<>(scenarioKeys.keySet())) {
                    untrack(key);
                }
            }
            retry.values().removeIf(scenarioName::equals);
        }

        // Keeps the removals in flight: each ends through its own caller, so a key still has at most one.
        synchronized void clear() {
            scenarioByKey.clear();
            keysByScenario.clear();
            retry.clear();
            evictedAgain.clear();
            characters = 0;
        }

        private static long weight(String key) {
            return key.length() + ISOLATION_KEY_OVERHEAD_CHARACTERS;
        }
    }

    /**
     * Called after an isolated scenario state is read (and found) or written. An evicted state is removed
     * with a version-checked remove, and this node runs at most one removal of a key at a time, so a
     * change this node makes to that state after the eviction read it is kept, and that change's own
     * call here tracks the key again. A key deleted and re-created in between by a clear or reset, or by
     * another node, can still lose its new state. A failed removal never fails the caller: the call stops
     * at its first failure, and later calls retry the keys it did not remove.
     */
    private void usedIsolationKey(String scenarioName, String isolation, String key) {
        if (isolation == null) {
            return;
        }
        List<String> evicted = isolationKeys.use(scenarioName, key);
        if (evicted.isEmpty()) {
            return;
        }
        KeyValueStore<String> store = scenarioStates;
        int next = 0;
        try {
            // stops at the first failure; the finally ends that key and every key after it, each once
            while (next < evicted.size() && removeEvicted(store, evicted.get(next))) {
                next++;
            }
        } finally {
            for (int i = next; i < evicted.size(); i++) {
                isolationKeys.removalFailed(evicted.get(i));
            }
        }
    }

    private boolean removeEvicted(KeyValueStore<String> store, String evicted) {
        try {
            do {
                store.get(evicted).ifPresent(state -> store.compareAndRemove(evicted, state.getVersion()));
            } while (isolationKeys.removedOrRepeat(evicted));
            return true;
        } catch (RuntimeException e) {
            warnRemovalFailed(e);
            Runnable seam = afterFailedRemoval;
            if (seam != null) {
                seam.run();
            }
            return false;
        }
    }

    // At most one warning per interval, counting the failures it did not log.
    private void warnRemovalFailed(RuntimeException e) {
        long now = System.currentTimeMillis();
        long next = nextRemovalWarningMillis.get();
        if (now < next || !nextRemovalWarningMillis.compareAndSet(next, now + REMOVAL_WARNING_INTERVAL_MILLIS)) {
            suppressedRemovalWarnings.incrementAndGet();
            return;
        }
        long suppressed = suppressedRemovalWarnings.getAndSet(0);
        try {
            if (MOCK_SERVER_LOGGER.isEnabledForInstance(WARN)) {
                MOCK_SERVER_LOGGER.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.WARN)
                    .setLogLevel(WARN)
                    .setMessageFormat("could not remove the state of an evicted isolated scenario session ({}); it is kept and later uses retry it; {} more failures since the last warning")
                    .setArguments(e.getClass().getName(), suppressed));
            }
        } catch (RuntimeException logFailure) {
            // the warning is best effort; the request must not fail because logging did
        }
    }

    // Test seam: runs on the failure path only, after a failed removal and before its key is ended.
    volatile Runnable afterFailedRemoval;

    int isolationRemovalsInFlight() {
        return isolationKeys.removalsInFlight();
    }

    int isolationRemovalsToRetry() {
        return isolationKeys.removalsToRetry();
    }

    boolean tracksIsolationKey(String key) {
        return isolationKeys.tracks(key);
    }

    /**
     * Replaces the scenario states store. Called by
     * {@link RequestMatchers#setStateBackend} when a backend is wired
     * (or removed). Existing state in the old store is NOT migrated —
     * the caller is responsible for resetting if needed.
     *
     * @param scenarioStates the new KV store (must not be null)
     */
    public void setScenarioStates(KeyValueStore<String> scenarioStates) {
        Objects.requireNonNull(scenarioStates, "scenarioStates");
        isolationKeys.clear();
        this.scenarioStates = scenarioStates;
    }

    // --- Composite key ---

    static final class ScenarioKey {
        private final String scenarioName;
        private final String isolation; // null = legacy single-key behaviour

        ScenarioKey(String scenarioName, String isolation) {
            this.scenarioName = scenarioName;
            this.isolation = isolation;
        }

        String getScenarioName() {
            return scenarioName;
        }

        String getIsolation() {
            return isolation;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            ScenarioKey that = (ScenarioKey) o;
            return Objects.equals(scenarioName, that.scenarioName) &&
                Objects.equals(isolation, that.isolation);
        }

        @Override
        public int hashCode() {
            return Objects.hash(scenarioName, isolation);
        }

        /**
         * Serializes this key to an unambiguous length-prefixed string format.
         * <p>
         * Format: {@code <len(name)>:<name>:<flag>} for null isolation, or
         * {@code <len(name)>:<name>:V<len(isolation)>:<isolation>} for non-null isolation.
         * <p>
         * The flag character distinguishes null isolation ({@code N}) from a
         * non-null (possibly empty) isolation value ({@code V}). Length-prefixing
         * both components makes the encoding provably lossless for ALL strings,
         * including those containing colons, brackets, or any other character.
         * <p>
         * Examples:
         * <ul>
         *   <li>{@code ("test", null)} &rarr; {@code "4:test:N"}</li>
         *   <li>{@code ("test", "s1")} &rarr; {@code "4:test:V2:s1"}</li>
         *   <li>{@code ("test[1]", null)} &rarr; {@code "7:test[1]:N"}</li>
         *   <li>{@code ("test", "")} &rarr; {@code "4:test:V0:"}</li>
         * </ul>
         */
        @Override
        public String toString() {
            if (isolation == null) {
                return scenarioName.length() + ":" + scenarioName + ":N";
            }
            return scenarioName.length() + ":" + scenarioName + ":V" + isolation.length() + ":" + isolation;
        }
    }

    // --- Legacy single-arg methods (backward-compatible, delegation to composite) ---

    public String getState(String scenarioName) {
        return getState(scenarioName, null);
    }

    public void setState(String scenarioName, String state) {
        setState(scenarioName, null, state);
    }

    public boolean matchesState(String scenarioName, String requiredState) {
        return matchesState(scenarioName, null, requiredState);
    }

    public boolean matchesAndTransition(String scenarioName, String requiredState, String newState) {
        return matchesAndTransition(scenarioName, null, requiredState, newState);
    }

    public void transitionState(String scenarioName, String newState) {
        transitionState(scenarioName, null, newState);
    }

    // --- Composite-key overloads ---

    public String getState(String scenarioName, String isolation) {
        if (scenarioName == null) {
            return STARTED;
        }
        String key = new ScenarioKey(scenarioName, isolation).toString();
        Optional<Versioned<String>> state = scenarioStates.get(key);
        if (state.isPresent()) {
            usedIsolationKey(scenarioName, isolation, key);
        }
        return state.map(Versioned::getValue).orElse(STARTED);
    }

    public void setState(String scenarioName, String isolation, String state) {
        if (scenarioName == null || state == null) {
            return;
        }
        String key = new ScenarioKey(scenarioName, isolation).toString();
        scenarioStates.put(key, state);
        usedIsolationKey(scenarioName, isolation, key);
    }

    public boolean matchesState(String scenarioName, String isolation, String requiredState) {
        if (scenarioName == null || requiredState == null) {
            return true;
        }
        return requiredState.equals(getState(scenarioName, isolation));
    }

    /**
     * Atomically checks whether the scenario is in {@code requiredState}
     * and, if so, transitions it to {@code newState}. Uses
     * {@link KeyValueStore#compareAndSet} for cross-node atomicity when
     * backed by a replicated store.
     * <p>
     * For the in-memory default backend, this is equivalent to a
     * {@code ConcurrentHashMap.compute()} — identical single-node
     * behaviour with no performance overhead.
     * <p>
     * When the scenario key does not yet exist in the store (first access),
     * the implicit state is {@link #STARTED}. If {@code requiredState}
     * equals "Started", the key is created with a {@code put()} (since
     * there is no prior version to CAS against), then immediately CAS'd
     * to the new state to guard against concurrent first-access races.
     *
     * @param scenarioName  the scenario name (null = always matches)
     * @param isolation     the isolation key (null = legacy single-key)
     * @param requiredState the state that must be current for the transition
     * @param newState      the target state (null = no-op transition)
     * @return true if the current state matched {@code requiredState}
     *         (and the transition was applied if {@code newState != null})
     */
    public boolean matchesAndTransition(String scenarioName, String isolation, String requiredState, String newState) {
        if (scenarioName == null || requiredState == null) {
            return true;
        }
        String key = new ScenarioKey(scenarioName, isolation).toString();

        // CAS loop: retry on version conflict (rare under contention)
        for (int attempt = 0; attempt < 100; attempt++) {
            Optional<Versioned<String>> current = scenarioStates.get(key);

            if (current.isPresent()) {
                // Key exists in the store
                String effectiveState = current.get().getValue();
                usedIsolationKey(scenarioName, isolation, key);
                if (!requiredState.equals(effectiveState)) {
                    return false;
                }
                // State matches — apply transition
                if (newState == null) {
                    return true; // match-only, no transition
                }
                if (scenarioStates.compareAndSet(key, current.get().getVersion(), newState)) {
                    usedIsolationKey(scenarioName, isolation, key);
                    return true;
                }
                // CAS failed: another writer changed the value — retry
                continue;
            } else {
                // Key does not exist — implicit state is STARTED
                if (!requiredState.equals(STARTED)) {
                    return false;
                }
                // State matches STARTED — apply transition
                if (newState == null) {
                    return true; // match-only, no transition
                }
                // Atomically create the key with the target state using
                // putIfAbsent so that only the first creator wins. If
                // another thread raced and created the key first,
                // putIfAbsent returns the existing value without
                // modifying the store — no lost-update risk.
                Optional<Versioned<String>> existing = scenarioStates.putIfAbsent(key, newState);
                if (!existing.isPresent()) {
                    // We were the first creator — transition complete
                    usedIsolationKey(scenarioName, isolation, key);
                    return true;
                }
                // Another thread created the key first. Re-read and
                // retry the CAS loop so we see the actual stored value.
                continue;
            }
        }
        // Exhausted retries (should not happen in practice)
        return false;
    }

    public void transitionState(String scenarioName, String isolation, String newState) {
        if (scenarioName != null && newState != null) {
            String key = new ScenarioKey(scenarioName, isolation).toString();
            scenarioStates.put(key, newState);
            usedIsolationKey(scenarioName, isolation, key);
        }
    }

    /**
     * Clears ALL isolation variants of the given scenario name.
     * Both the legacy null-isolation key and any composite keys with
     * the same scenario name are removed.
     */
    public void clear(String scenarioName) {
        if (scenarioName != null) {
            isolationKeys.clear(scenarioName);
            // Collect keys matching this scenario name, then remove them.
            // Uses parseKey to extract the scenario name from the length-prefixed
            // key format, ensuring exact match without prefix-collision ambiguity.
            scenarioStates.entries().forEach(entry -> {
                String key = entry.getKey();
                if (keyBelongsToScenario(key, scenarioName)) {
                    scenarioStates.remove(key);
                }
            });
        }
    }

    /**
     * Checks whether a serialized key string belongs to the given scenario name.
     * Parses the length-prefixed key format to extract the exact scenario name
     * and compares it for equality — no prefix-based matching that could collide
     * with names that are prefixes of other names.
     */
    static boolean keyBelongsToScenario(String key, String scenarioName) {
        ScenarioKey parsed = parseKey(key);
        return scenarioName.equals(parsed.getScenarioName());
    }

    public void reset() {
        isolationKeys.clear();
        scenarioStates.clear();
    }

    /**
     * Returns all states as a flat map of display key to state. For entries with
     * null isolation, the display key is just the scenario name. For entries with
     * non-null isolation, the display key is {@code "name[isolation]"}.
     * <p>
     * <strong>Warning:</strong> The display string format
     * ({@code "name[isolation]"}) is NOT a stable API — it is intended for display
     * and logging only. For programmatic access, use {@link #getAllStatesStructured()}.
     */
    public Map<String, String> getAllStates() {
        Map<String, String> result = new LinkedHashMap<>();
        scenarioStates.entries().forEach(entry -> {
            ScenarioKey parsed = parseKey(entry.getKey());
            String displayKey;
            if (parsed.getIsolation() == null) {
                displayKey = parsed.getScenarioName();
            } else {
                displayKey = parsed.getScenarioName() + "[" + parsed.getIsolation() + "]";
            }
            result.put(displayKey, entry.getValue());
        });
        return result;
    }

    /**
     * Returns all states as a map of {@link ScenarioKey} to state string,
     * suitable for programmatic access without relying on the display-oriented
     * string format produced by {@link #getAllStates()}.
     */
    public Map<ScenarioKey, String> getAllStatesStructured() {
        Map<ScenarioKey, String> result = new LinkedHashMap<>();
        scenarioStates.entries().forEach(entry -> {
            ScenarioKey scenarioKey = parseKey(entry.getKey());
            result.put(scenarioKey, entry.getValue());
        });
        return result;
    }

    /**
     * Parses a serialized key string back into a {@link ScenarioKey}.
     * <p>
     * Key format (length-prefixed, unambiguous):
     * <ul>
     *   <li>{@code <len>:<name>:N} &mdash; null isolation</li>
     *   <li>{@code <len>:<name>:V<len>:<isolation>} &mdash; non-null isolation</li>
     * </ul>
     *
     * @throws IllegalArgumentException if the key does not conform to the expected format
     */
    static ScenarioKey parseKey(String key) {
        // Parse name length
        int firstColon = key.indexOf(':');
        if (firstColon < 1) {
            throw new IllegalArgumentException("invalid scenario key format (missing name length): " + key);
        }
        int nameLen;
        try {
            nameLen = Integer.parseInt(key.substring(0, firstColon));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid scenario key format (bad name length): " + key, e);
        }
        if (nameLen < 0) {
            throw new IllegalArgumentException("invalid scenario key format (negative name length): " + key);
        }
        // Extract name; compare by subtraction so a length near Integer.MAX_VALUE cannot overflow
        int nameStart = firstColon + 1;
        if (nameLen >= key.length() - nameStart) {
            throw new IllegalArgumentException("invalid scenario key format (name length exceeds key): " + key);
        }
        int nameEnd = nameStart + nameLen;
        String scenarioName = key.substring(nameStart, nameEnd);
        // Expect ':' separator after name
        if (key.charAt(nameEnd) != ':') {
            throw new IllegalArgumentException("invalid scenario key format (missing separator after name): " + key);
        }
        // Flag character
        int flagPos = nameEnd + 1;
        if (flagPos >= key.length()) {
            throw new IllegalArgumentException("invalid scenario key format (missing flag): " + key);
        }
        char flag = key.charAt(flagPos);
        if (flag == 'N') {
            if (flagPos + 1 != key.length()) {
                throw new IllegalArgumentException("invalid scenario key format (trailing characters after flag): " + key);
            }
            return new ScenarioKey(scenarioName, null);
        } else if (flag == 'V') {
            // Parse isolation length
            int isoLenStart = flagPos + 1;
            int isoColon = key.indexOf(':', isoLenStart);
            if (isoColon < 0) {
                throw new IllegalArgumentException("invalid scenario key format (missing isolation length separator): " + key);
            }
            int isoLen;
            try {
                isoLen = Integer.parseInt(key.substring(isoLenStart, isoColon));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid scenario key format (bad isolation length): " + key, e);
            }
            if (isoLen < 0) {
                throw new IllegalArgumentException("invalid scenario key format (negative isolation length): " + key);
            }
            int isoStart = isoColon + 1;
            if (isoLen != key.length() - isoStart) {
                throw new IllegalArgumentException("invalid scenario key format (isolation length does not match key): " + key);
            }
            String isolation = key.substring(isoStart);
            return new ScenarioKey(scenarioName, isolation);
        } else {
            throw new IllegalArgumentException("invalid scenario key format (unknown flag '" + flag + "'): " + key);
        }
    }

    // --- Timed transitions ---

    /**
     * The one pending timed transition per scenario name. A transition fires only if it is still the
     * registered one when its delay elapses (the atomic {@code remove(name, pending)} decides), so replacing or
     * cancelling it is safe even while it is about to run; the replaced task is also cancelled on the
     * scheduler, so at most one task per scenario is queued.
     */
    private final ConcurrentHashMap<String, PendingTransition> pendingTransitions = new ConcurrentHashMap<>();

    private static final class PendingTransition {
        private Scheduler.PendingTask task;
        private boolean cancelled;

        synchronized void started(Scheduler.PendingTask task) {
            if (cancelled) {
                task.cancel();
            } else {
                this.task = task;
            }
        }

        synchronized void cancel() {
            cancelled = true;
            if (task != null) {
                task.cancel();
            }
        }
    }

    /**
     * Schedules a timed transition: after {@code transition.getTransitionAfterMs()} ms,
     * if the scenario is still in {@code transition.getCurrentState()}, it will be
     * advanced to {@code transition.getNextState()}.
     * <p>
     * Only one pending transition per scenario exists; scheduling a new transition for the
     * same scenario cancels the pending one.
     *
     * @param transition the transition descriptor (must have scenarioName, currentState, nextState, transitionAfterMs)
     * @param scheduler  the MockServer scheduler to use for delayed execution
     */
    public void scheduleTransition(TimedScenarioTransition transition, Scheduler scheduler) {
        String scenarioName = transition.getScenarioName();
        String currentState = transition.getCurrentState();
        String nextState = transition.getNextState();
        long delayMs = transition.getTransitionAfterMs();

        PendingTransition pending = new PendingTransition();
        PendingTransition replaced = pendingTransitions.put(scenarioName, pending);
        if (replaced != null) {
            replaced.cancel();
        }
        pending.started(scheduler.scheduleCancellable(() -> {
            if (pendingTransitions.remove(scenarioName, pending)) {
                matchesAndTransition(scenarioName, currentState, nextState);
            }
        }, delayMs));
    }

    /**
     * Cancels any pending timed transition for the given scenario name.
     */
    public void cancelPendingTransition(String scenarioName) {
        if (scenarioName != null) {
            PendingTransition pending = pendingTransitions.remove(scenarioName);
            if (pending != null) {
                pending.cancel();
            }
        }
    }

    /**
     * Cancels all pending timed transitions.
     */
    public void cancelAllPendingTransitions() {
        for (String scenarioName : pendingTransitions.keySet()) {
            cancelPendingTransition(scenarioName);
        }
    }
}
