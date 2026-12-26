package org.mockserver.wasm;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory store for WASM modules, keyed by module name.
 * Modules are stored as raw byte arrays (the compiled WASM binary).
 * <p>
 * The stored modules are bounded by count, per-module size, total size and the total estimated weight of
 * their parsed forms. The weight limit is the parse cache's own, so every stored module stays cached. The
 * limits scale with the maximum heap. Reads are lock-free; writes are serialised so the totals stay exact.
 */
public class WasmStore {

    /**
     * Maximum number of loaded modules: {@link WasmRuntime#MODULE_CACHE_MAX}, the parse cache's entry limit.
     * With {@link #MAX_TOTAL_WEIGHT} this keeps every loaded module's parsed form cached at once.
     */
    public static final int MAX_MODULES = WasmRuntime.MODULE_CACHE_MAX;
    /**
     * Per-module limit: 1/1024 of the maximum heap, between 256 KiB and 4 MiB (1 MiB for a 1 GiB heap), so a
     * module parses well within the default execution budget.
     */
    public static final int MAX_MODULE_BYTES = (int) Math.max(256L * 1024, Math.min(4L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 1024));
    /**
     * Total estimated weight of the loaded modules' parsed forms: {@link WasmRuntime#MODULE_CACHE_MAX_WEIGHT},
     * a tenth of the maximum heap.
     */
    public static final long MAX_TOTAL_WEIGHT = WasmRuntime.MODULE_CACHE_MAX_WEIGHT;
    /**
     * Total size limit: 1/16 of the maximum heap, between {@link #MAX_MODULE_BYTES} and 128 MiB. The weight
     * limit is usually reached first; this bounds the stored bytes themselves.
     */
    public static final long MAX_TOTAL_BYTES = Math.max(MAX_MODULE_BYTES, Math.min(128L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16));

    private static final WasmStore INSTANCE = new WasmStore();

    private final ConcurrentHashMap<String, byte[]> modules = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> weights = new ConcurrentHashMap<>();
    private final int maxModules;
    private final int maxModuleBytes;
    private final long maxTotalBytes;
    private final long maxTotalWeight;
    private long totalBytes;
    private long totalWeight;

    WasmStore() {
        this(MAX_MODULES, MAX_MODULE_BYTES, MAX_TOTAL_BYTES, MAX_TOTAL_WEIGHT);
    }

    WasmStore(int maxModules, int maxModuleBytes, long maxTotalBytes) {
        this(maxModules, maxModuleBytes, maxTotalBytes, Long.MAX_VALUE);
    }

    WasmStore(int maxModules, int maxModuleBytes, long maxTotalBytes, long maxTotalWeight) {
        this.maxModules = maxModules;
        this.maxModuleBytes = maxModuleBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.maxTotalWeight = maxTotalWeight;
    }

    public static WasmStore getInstance() {
        return INSTANCE;
    }

    /**
     * Store a module, replacing any module already stored under the name, with its weight estimated from its
     * size alone. Uploads use {@link #put(String, byte[], long)} with the weight {@link WasmRuntime#validate}
     * returns.
     *
     * @throws WasmModuleLimitException if the module, or the store after adding it, would exceed a limit;
     *                                  the store is left unchanged
     */
    public void put(String name, byte[] wasmBytes) {
        put(name, wasmBytes, wasmBytes == null ? 0 : WasmRuntime.WEIGHT_PER_BYTE * wasmBytes.length);
    }

    /**
     * Store a module whose parsed form weighs {@code weight}, replacing any module already stored under the name.
     *
     * @throws WasmModuleLimitException if the module, or the store after adding it, would exceed a limit;
     *                                  the store is left unchanged
     */
    public synchronized void put(String name, byte[] wasmBytes, long weight) {
        if (name == null || wasmBytes == null) {
            return;
        }
        long newTotal = checkCanStore(name, wasmBytes.length);
        long newTotalWeight = checkWeight(name, weight);
        byte[] replaced = modules.put(name, wasmBytes);
        weights.put(name, weight);
        totalBytes = newTotal;
        totalWeight = newTotalWeight;
        if (replaced != null && !java.util.Arrays.equals(replaced, wasmBytes)) {
            WasmRuntime.invalidate(replaced);
        }
        // a re-uploaded module is a new module: let its first shaping failure be reported again
        WasmResponseShaper.forgetWarning(name);
    }

    /**
     * Check that a module of {@code length} bytes could be stored under {@code name} now, without storing it,
     * so an upload can be refused before it is parsed.
     *
     * @return the total stored bytes after such a store
     * @throws WasmModuleLimitException if storing it would exceed a limit
     */
    public synchronized long checkCanStore(String name, int length) {
        checkModuleSize(length, maxModuleBytes);
        byte[] existing = modules.get(name);
        if (existing == null && modules.size() >= maxModules) {
            throw new WasmModuleLimitException("cannot load WASM module '" + name + "': " + maxModules
                + " modules are already loaded; remove a module first");
        }
        long newTotal = totalBytes - (existing == null ? 0 : existing.length) + length;
        if (newTotal > maxTotalBytes) {
            throw new WasmModuleLimitException("cannot load WASM module '" + name + "': loaded modules would total "
                + newTotal + " bytes, over the " + maxTotalBytes + "-byte limit (1/16 of the maximum heap, up to 128 MiB, so it"
                + " can be raised with -Xmx); remove a module first");
        }
        return newTotal;
    }

    /**
     * Check that a module whose parsed form weighs {@code weight} could be stored under {@code name} now, as well
     * as {@link #checkCanStore(String, int)}, so an upload can be refused before it is parsed.
     *
     * @throws WasmModuleLimitException if storing it would exceed a limit
     */
    public synchronized void checkCanStore(String name, int length, long weight) {
        checkCanStore(name, length);
        checkWeight(name, weight);
    }

    /** @return the total weight after storing a module of {@code weight} under {@code name} */
    private long checkWeight(String name, long weight) {
        Long existingWeight = weights.get(name);
        long newTotalWeight = totalWeight - (existingWeight == null ? 0 : existingWeight) + weight;
        if (newTotalWeight > maxTotalWeight) {
            throw new WasmModuleLimitException("cannot load WASM module '" + name + "': loaded modules would need about "
                + (newTotalWeight >> 20) + " MiB of heap once loaded, over the " + (maxTotalWeight >> 20)
                + " MiB limit (1/10 of the maximum heap, so it can be raised with -Xmx); remove a module first");
        }
        return newTotalWeight;
    }

    /**
     * Run {@code action} if {@code wasmBytes} is still the module stored under {@code name}, under the store's
     * lock, so a module is cached only while it is stored.
     */
    public synchronized void ifStored(String name, byte[] wasmBytes, Runnable action) {
        if (name != null && wasmBytes != null && modules.get(name) == wasmBytes) {
            action.run();
        }
    }

    /**
     * @throws WasmModuleLimitException if a module of {@code length} bytes is over the per-module limit
     */
    public static void checkModuleSize(int length) {
        checkModuleSize(length, MAX_MODULE_BYTES);
    }

    private static void checkModuleSize(int length, int maxModuleBytes) {
        if (length > maxModuleBytes) {
            throw new WasmModuleLimitException("WASM module is " + length + " bytes, over the " + maxModuleBytes + "-byte limit"
                + " (1/1024 of the maximum heap, up to 4 MiB, so it can be raised with -Xmx)");
        }
    }

    public byte[] get(String name) {
        return name != null ? modules.get(name) : null;
    }

    public boolean contains(String name) {
        return name != null && modules.containsKey(name);
    }

    public synchronized void remove(String name) {
        if (name != null) {
            byte[] removed = modules.remove(name);
            if (removed != null) {
                totalBytes -= removed.length;
                Long removedWeight = weights.remove(name);
                totalWeight -= removedWeight == null ? 0 : removedWeight;
                WasmResponseShaper.forgetWarning(name);
                // release the cached parsed form of these bytes (content-keyed, so safe even if
                // another name happens to map to identical bytes — it would simply be re-parsed)
                WasmRuntime.invalidate(removed);
            }
        }
    }

    public List<String> listNames() {
        return new ArrayList<>(modules.keySet());
    }

    public synchronized void reset() {
        modules.clear();
        weights.clear();
        totalBytes = 0;
        totalWeight = 0;
        WasmResponseShaper.resetWarnings();
        WasmRuntime.invalidateAll();
    }

    /**
     * Raised when storing a module would exceed a {@link WasmStore} limit.
     */
    public static class WasmModuleLimitException extends RuntimeException {
        public WasmModuleLimitException(String message) {
            super(message);
        }
    }
}
