package org.mockserver.wasm;

import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import org.junit.After;
import org.junit.Before;
import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.IntSupplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;

/**
 * Verifies that {@link WasmRuntime} parses/validates a module's bytes at most once and reuses the
 * cached {@link WasmModule} across repeated match calls (and across separate {@link WasmRuntime}
 * instances built from the same bytes), while distinct bytes get distinct cached entries.
 * <p>
 * Parsing/validating the WASM binary is chicory's most expensive step and is pure given the bytes,
 * so the cache must turn the per-request re-parse into a one-time cost. The proof here is by object
 * identity: a re-parse would produce a <em>new</em> {@link WasmModule} object, so observing the
 * <em>same</em> object on the second call shows the cache served it rather than re-parsing.
 * <p>
 * Two real, prebuilt modules are used ({@code amount-over-1000.wasm} and {@code match-request.wasm})
 * so that "distinct modules cached separately" exercises genuinely parseable, byte-different inputs.
 */
public class WasmRuntimeModuleCacheTest {

    @Before
    @After
    public void clearCache() {
        // isolate from any module cached by other tests (and leave the cache clean afterwards)
        WasmRuntime.invalidateAll();
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = WasmRuntimeModuleCacheTest.class.getResourceAsStream(name)) {
            assertThat("test resource " + name + " must be on the classpath", in, notNullValue());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static byte[] amountModule() throws IOException {
        return resource("amount-over-1000.wasm");
    }

    private static byte[] requestModule() throws IOException {
        return resource("match-request.wasm");
    }

    @Test
    public void shouldParseSameModuleOnceAndReuseAcrossCalls() throws IOException {
        byte[] bytes = amountModule();
        WasmRuntime runtime = new WasmRuntime(bytes);

        // first call parses + caches; behaviour must still be correct
        assertThat(runtime.callMatch("{\"amount\": 5000}"), is(true));
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));
        WasmModule firstParsed = WasmRuntime.MODULE_CACHE.values().get(0);
        assertThat(firstParsed, notNullValue());

        // subsequent calls (same instance) must reuse the cached parsed module, not re-parse
        assertThat(runtime.callMatch("{\"amount\": 10}"), is(false));
        assertThat(runtime.callMatch("{\"amount\": 2500}"), is(true));
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));
        assertThat(WasmRuntime.MODULE_CACHE.values().get(0), sameInstance(firstParsed));
    }

    @Test
    public void shouldReuseCachedModuleAcrossSeparateRuntimeInstances() throws IOException {
        new WasmRuntime(amountModule()).callMatch("{\"amount\": 5000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));
        WasmModule firstParsed = WasmRuntime.MODULE_CACHE.values().get(0);

        // a brand-new runtime over identical (but freshly read) bytes must hit the cache (same parsed
        // object), since the cache is keyed by content hash, not by the WasmRuntime instance
        new WasmRuntime(amountModule()).callMatch("{\"amount\": 9000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));
        assertThat(WasmRuntime.MODULE_CACHE.values().get(0), sameInstance(firstParsed));
    }

    @Test
    public void shouldCacheDistinctModulesSeparately() throws IOException {
        new WasmRuntime(amountModule()).callMatch("{\"amount\": 5000}");
        new WasmRuntime(requestModule()).callMatch("{\"amount\": 5000}");

        // two distinct module binaries -> two distinct cached entries
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(2));
    }

    @Test
    public void shouldInvalidateCachedModuleByContent() throws IOException {
        byte[] bytes = amountModule();
        new WasmRuntime(bytes).callMatch("{\"amount\": 5000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));

        WasmRuntime.invalidate(bytes);
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));

        // a subsequent call re-parses and re-caches, still producing correct results
        assertThat(new WasmRuntime(bytes).callMatch("{\"amount\": 5000}"), is(true));
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));
    }

    @Test
    public void shouldInvalidateAllCachedModules() throws IOException {
        new WasmRuntime(amountModule()).callMatch("{\"amount\": 5000}");
        new WasmRuntime(requestModule()).callMatch("{\"amount\": 5000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(2));

        WasmRuntime.invalidateAll();
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));
    }

    @Test
    public void shouldEvictCachedModuleViaWasmStoreRemove() throws IOException {
        byte[] bytes = amountModule();
        WasmStore store = WasmStore.getInstance();
        try {
            store.put("cache-test-module", bytes);
            // populate the cache by running the module
            new WasmRuntime(store.get("cache-test-module")).callMatch("{\"amount\": 5000}");
            assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));

            // removing the module from the store must drop its parsed form from the cache
            store.remove("cache-test-module");
            assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));
        } finally {
            store.remove("cache-test-module");
        }
    }

    @Test
    public void shouldClearCacheOnWasmStoreReset() throws IOException {
        WasmStore store = WasmStore.getInstance();
        store.put("reset-test-module", amountModule());
        new WasmRuntime(store.get("reset-test-module")).callMatch("{\"amount\": 5000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(1));

        store.reset();
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));
    }

    /**
     * A valid, distinct module per {@code i}: the empty module plus one custom section whose payload is
     * {@code i}, so each has its own content hash.
     */
    private static byte[] distinctModule(int i) {
        return new byte[]{
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            // custom section (id 0), 4 bytes: name length 1, name "x", then two payload bytes
            0x00, 0x04, 0x01, 0x78, (byte) (i >> 8), (byte) i
        };
    }

    private static void parse(byte[] module) {
        // budget 0 runs inline; the module has no export so it fails closed, but only after it is parsed
        new WasmRuntime(module, 256, 0L).callMatch("");
    }

    @Test
    public void shouldEvictTheLeastRecentlyUsedModuleOnceTheCacheIsFull() {
        byte[][] modules = new byte[WasmRuntime.MODULE_CACHE_MAX + 1][];
        for (int i = 0; i < modules.length; i++) {
            modules[i] = distinctModule(i);
        }
        for (int i = 0; i < WasmRuntime.MODULE_CACHE_MAX; i++) {
            parse(modules[i]);
        }
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(WasmRuntime.MODULE_CACHE_MAX));

        // touch the oldest entry, then add one more: the least recently USED (module 1) is evicted
        parse(modules[0]);
        parse(modules[WasmRuntime.MODULE_CACHE_MAX]);

        assertThat(WasmRuntime.MODULE_CACHE.size(), is(WasmRuntime.MODULE_CACHE_MAX));
        assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(modules[0], 256)), is(true));
        assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(modules[1], 256)), is(false));
        assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(modules[WasmRuntime.MODULE_CACHE_MAX], 256)), is(true));
    }

    @Test
    public void shouldHashTheSameModuleBytesOnlyOnce() throws IOException {
        byte[] bytes = amountModule();

        assertThat(WasmRuntime.contentKey(bytes), sameInstance(WasmRuntime.contentKey(bytes)));
        // a different array with the same content still gets the same key
        assertThat(WasmRuntime.contentKey(amountModule()), is(WasmRuntime.contentKey(bytes)));
    }

    @Test(timeout = 20000)
    public void shouldServeACachedModuleWhileAnotherModuleIsBeingParsed() throws Exception {
        byte[] cached = amountModule();
        new WasmRuntime(cached, 256, 0L).callMatch("{\"amount\": 5000}");
        byte[] slow = requestModule();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Function<byte[], WasmModule> blockingParser = bytes -> {
            parsing.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Parser.parse(bytes);
        };
        Thread slowParse = new Thread(() -> new WasmRuntime(slow, 256, 0L, null, blockingParser).callMatch("{}"));
        ExecutorService probe = Executors.newSingleThreadExecutor();
        try {
            slowParse.start();
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));

            Future<Boolean> hit = probe.submit(() -> new WasmRuntime(cached, 256, 0L).callMatch("{\"amount\": 5000}"));

            assertThat("a cache hit must not wait for an unrelated module's parse", hit.get(5, TimeUnit.SECONDS), is(true));
        } finally {
            release.countDown();
            slowParse.join(10_000);
            probe.shutdownNow();
        }
    }

    // --- validation (the upload path) ---

    private static WasmRuntime.WasmValidationException validationFailure(WasmRuntime runtime) {
        return assertThrows(WasmRuntime.WasmValidationException.class, runtime::validateWithinBudget);
    }

    @Test
    public void shouldValidateAndCacheARealModule() throws IOException {
        byte[] bytes = amountModule();

        WasmRuntime.validate(bytes, null);

        assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(bytes, 256)), is(true));
    }

    @Test
    public void shouldRejectBytesThatAreNotAWasmModuleWithoutCachingThem() {
        byte[] bytes = "not webassembly".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        WasmRuntime.WasmValidationException refused = assertThrows(WasmRuntime.WasmValidationException.class, () -> WasmRuntime.validate(bytes, null));

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage(), is("not a valid WASM module: missing the WASM magic number"));
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));
    }

    @Test
    public void shouldReturnChicorysMessageForAMalformedModule() {
        // a valid header followed by a section that claims more bytes than exist
        byte[] truncated = {0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x05, 0x01, 0x60};

        WasmRuntime.WasmValidationException refused = assertThrows(WasmRuntime.WasmValidationException.class, () -> WasmRuntime.validate(truncated, null));

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage(), startsWith("not a valid WASM module: "));
    }

    @Test
    public void shouldGiveAFixedMessageForAnUnexpectedParserFailure() throws IOException {
        WasmRuntime runtime = new WasmRuntime(amountModule(), 256, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            throw new IllegalStateException("internal detail");
        });

        WasmRuntime.WasmValidationException refused = validationFailure(runtime);

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage(), is("not a valid WASM module"));
    }

    @Test
    public void shouldMapAnErrorDuringTheParseToTooLargeWithoutCaching() throws IOException {
        byte[] bytes = amountModule();
        WasmRuntime runtime = new WasmRuntime(bytes, 256, 5_000L, Executors.newSingleThreadExecutor(), b -> {
            throw new OutOfMemoryError("simulated");
        });

        WasmRuntime.WasmValidationException refused = validationFailure(runtime);

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.TOO_LARGE));
        assertThat(refused.getMessage(), containsString("-Xmx"));
        assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(bytes, 256)), is(false));
    }

    @Test(timeout = 20000)
    public void shouldMapAParseOverTheBudgetToTooLarge() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        // the parse ignores the budget's interrupt, as chicory's does, so it cannot finish as the budget expires
        WasmRuntime runtime = new WasmRuntime(amountModule(), 256, 300L, pool, bytes -> {
            com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(release);
            return Parser.parse(bytes);
        });
        try {
            WasmRuntime.WasmValidationException refused = validationFailure(runtime);

            assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.TOO_LARGE));
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
        assertThat("a parse its caller gave up on must not be cached", WasmRuntime.MODULE_CACHE.size(), is(0));
    }

    @Test(timeout = 30000)
    public void shouldBoundTheWaitForAParseWhenTheBudgetIsDisabled() throws Exception {
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        byte[] held = requestModule();
        Thread holder = new Thread(() -> new WasmRuntime(held, 256, 0L, null, bytes -> {
            parsing.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Parser.parse(bytes);
        }).callMatch("{}"));
        try {
            holder.start();
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));

            WasmRuntime.WasmValidationException refused = validationFailure(new WasmRuntime(amountModule(), 256, 0L));

            assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.BUSY));
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    public void shouldKeyTheCacheByTheMemoryLimitSoALowerLimitIsCheckedAgain() {
        // 2000 globals pass the pre-check under 256 pages but not under 1 page
        byte[] module = WasmTestModules.matchModule(new byte[0], WasmTestModules.globals(2_000), new byte[0], WasmTestModules.noLocals(),
            WasmTestModules.concat(WasmTestModules.i32Const(1), new byte[]{0x0b}));

        assertThat(new WasmRuntime(module, 256, 0L).callMatch("{}"), is(true));

        assertThat("a module cached under a higher limit must not skip the lower limit's pre-check", new WasmRuntime(module, 1, 0L).callMatch("{}"), is(false));
    }

    @Test
    public void shouldInvalidateAModuleUnderEveryMemoryLimit() throws IOException {
        byte[] bytes = amountModule();
        new WasmRuntime(bytes, 256, 0L).callMatch("{\"amount\": 5000}");
        new WasmRuntime(bytes, 128, 0L).callMatch("{\"amount\": 5000}");
        assertThat(WasmRuntime.MODULE_CACHE.size(), is(2));

        WasmRuntime.invalidate(bytes);

        assertThat(WasmRuntime.MODULE_CACHE.size(), is(0));
        assertThat(WasmRuntime.MODULE_CACHE.totalWeight(), is(0L));
    }

    @Test
    public void shouldRejectADeclaredDataLengthOverTheSectionWithoutParsingIt() {
        java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
        data.write(0x01);
        data.write(0x01);
        WasmTestModules.unsigned(data, 0x7fff_fff0L);
        byte[] module = WasmTestModules.concat(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00}, WasmTestModules.section(11, data.toByteArray()));
        java.util.concurrent.atomic.AtomicBoolean parsed = new java.util.concurrent.atomic.AtomicBoolean();
        WasmRuntime runtime = new WasmRuntime(module, 256, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            parsed.set(true);
            return Parser.parse(bytes);
        });

        WasmRuntime.WasmValidationException refused = validationFailure(runtime);

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage(), containsString("data segment bytes"));
        assertThat(parsed.get(), is(false));
    }

    @Test(timeout = 20000)
    public void shouldReportBusyWhileAnotherParseHoldsThePermit() throws Exception {
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        byte[] slow = requestModule();
        Thread holder = new Thread(() -> new WasmRuntime(slow, 256, 0L, null, bytes -> {
            parsing.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Parser.parse(bytes);
        }).callMatch("{}"));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            holder.start();
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));

            WasmRuntime.WasmValidationException refused = validationFailure(new WasmRuntime(amountModule(), 256, 300L, pool));

            assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.BUSY));
        } finally {
            release.countDown();
            holder.join(10_000);
            pool.shutdownNow();
        }
    }

    @Test
    public void shouldRejectAModuleWhoseLocalsWouldExpandTheParsedFormWithoutParsingIt() {
        // a few kilobytes declaring a hundred million locals
        byte[] amplifying = WasmTestModules.manyLocalsModule(2_000, 50_000);
        java.util.concurrent.atomic.AtomicBoolean parsed = new java.util.concurrent.atomic.AtomicBoolean();
        WasmRuntime runtime = new WasmRuntime(amplifying, 256, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            parsed.set(true);
            return Parser.parse(bytes);
        });

        WasmRuntime.WasmValidationException refused = validationFailure(runtime);

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage(), containsString("locals in one function"));
        assertThat("the pre-check must refuse it before chicory expands it", parsed.get(), is(false));
    }

    // --- modules whose checking would cost far more than their size ---

    private static WasmRuntime.WasmValidationException refusedWithoutParsing(byte[] module) {
        java.util.concurrent.atomic.AtomicBoolean parsed = new java.util.concurrent.atomic.AtomicBoolean();
        WasmRuntime runtime = new WasmRuntime(module, 256, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            parsed.set(true);
            return Parser.parse(bytes);
        });
        WasmRuntime.WasmValidationException refused = validationFailure(runtime);
        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat("refused by the pre-check, before any parse", parsed.get(), is(false));
        return refused;
    }

    @Test
    public void shouldRejectRepeatedMultiResultCallsWithoutParsingThem() {
        byte[] module = WasmTestModules.multiResultCallsModule(100, 1_000);

        assertThat(refusedWithoutParsing(module).getMessage(), containsString("results in one function type"));
    }

    @Test
    public void shouldRejectRepeatedPopsOnAnEmptyStackWithoutParsingThem() {
        for (int opcode : new int[]{0x1a, 0x1b}) {
            byte[] module = WasmTestModules.repeatedOpcodeModule(opcode, WasmModuleInspector.MAX_FUNCTION_BODY_BYTES);

            assertThat(refusedWithoutParsing(module).getMessage(), containsString("bytes in one function body"));
        }
    }

    @Test
    public void shouldRejectAWideBrTableWithoutParsingIt() {
        byte[] module = WasmTestModules.brTableModule(WasmModuleInspector.MAX_FUNCTION_TYPE_ARITY, WasmModuleInspector.MAX_FUNCTION_BODY_BYTES, 1);

        assertThat(refusedWithoutParsing(module).getMessage(), containsString("bytes in one function body"));
    }

    @Test
    public void shouldRejectDeclaredSupertypesWithoutParsingThem() {
        assertThat(refusedWithoutParsing(WasmTestModules.supertypeChainModule(40)).getMessage(), containsString("supertypes are not supported"));
    }

    @Test
    public void shouldRejectRecursiveGroupsOfSeveralTypesWithoutParsingThem() {
        assertThat(refusedWithoutParsing(WasmTestModules.recursiveGroupPairModule(1_000)).getMessage(), containsString("recursive type groups"));
    }

    @Test
    public void shouldRejectReferencesToADeclaredTypeWithoutParsingThem() {
        assertThat(refusedWithoutParsing(WasmTestModules.typedReferenceChainsModule(40)).getMessage(), containsString("references to a declared type"));
    }

    @Test
    public void shouldRejectManyCustomSectionsWithoutParsingThem() {
        assertThat(refusedWithoutParsing(WasmTestModules.customSectionsModule(100_000)).getMessage(), containsString("custom sections"));
    }

    @Test
    public void shouldRefuseAModuleTooHeavyToCacheWithoutParsingIt() {
        int locals = WasmModuleInspector.CHICORY_MAX_FUNCTION_LOCALS;
        long functions = WasmRuntime.MODULE_CACHE_MAX_WEIGHT / (8L * locals) + 1;
        Assume.assumeTrue("heap too large to build the module", functions * locals <= new WasmModuleInspector.Limits(65_536).maxModuleLocals);
        byte[] module = WasmTestModules.manyFunctionsWithLocalsModule((int) functions, locals);
        java.util.concurrent.atomic.AtomicBoolean parsed = new java.util.concurrent.atomic.AtomicBoolean();
        WasmRuntime runtime = new WasmRuntime(module, 65_536, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            parsed.set(true);
            return Parser.parse(bytes);
        });

        WasmRuntime.WasmValidationException refused = validationFailure(runtime);

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.TOO_LARGE));
        assertThat(refused.getMessage(), containsString("-Xmx"));
        assertThat("refused before any parse", parsed.get(), is(false));
    }

    @Test
    public void shouldKeepAnUnsharedParseOutOfTheSharedCache() {
        byte[] module = distinctModule(7_001);
        java.util.concurrent.atomic.AtomicInteger parses = new java.util.concurrent.atomic.AtomicInteger();
        WasmRuntime runtime = new WasmRuntime(module, 256, 5_000L, Executors.newSingleThreadExecutor(), bytes -> {
            parses.incrementAndGet();
            return Parser.parse(bytes);
        }).markUnshared(new WasmRuntime.UnsharedWeight(WasmRuntime.MODULE_CACHE_MAX_WEIGHT));
        try {
            long weight = runtime.validateWithinBudget();
            runtime.callMatch("{}");

            assertThat("validated once, then reused", parses.get(), is(1));
            assertThat(weight, is(WasmRuntime.parsedWeight(module.length, WasmModuleInspector.inspect(module, 256))));
            assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(module, 256)), is(false));

            runtime.cacheParsedModule();

            assertThat(WasmRuntime.MODULE_CACHE.containsKey(WasmRuntime.cacheKey(module, 256)), is(true));
        } finally {
            runtime.release();
            WasmRuntime.invalidate(module);
        }
    }

    @Test
    public void shouldKeepEveryModuleTheStoreAdmitsCached() {
        long budget = 150_000;
        WasmStore store = new WasmStore(WasmStore.MAX_MODULES, WasmStore.MAX_MODULE_BYTES, Long.MAX_VALUE, budget);
        WasmRuntime.ModuleCache cache = new WasmRuntime.ModuleCache(WasmRuntime.MODULE_CACHE_MAX, budget);
        java.util.List<String> stored = new java.util.ArrayList<>();
        for (int i = 0; i < WasmStore.MAX_MODULES; i++) {
            byte[] module = distinctModule(8_000 + i);
            long weight = WasmRuntime.parsedWeight(module.length, WasmModuleInspector.inspect(module, 256));
            try {
                store.put("m" + i, module, weight);
            } catch (WasmStore.WasmModuleLimitException full) {
                break;
            }
            cache.put("m" + i, parsed(module), weight);
            stored.add("m" + i);
        }

        assertThat("the store filled up by weight", stored.size() < WasmStore.MAX_MODULES, is(true));
        for (String name : stored) {
            assertThat(name + " is still cached", cache.containsKey(name), is(true));
        }
    }

    private static final byte[] LOOP = {0x03, 0x40, 0x0b};
    private static final byte[] IF = {0x41, 0x00, 0x04, 0x40, 0x0b};
    private static final byte[] BLOCK = {0x02, 0x40, 0x0b};

    private static int bodiesAtTheSizeLimit() {
        return (WasmStore.MAX_MODULE_BYTES - 1024) / (WasmModuleInspector.MAX_FUNCTION_BODY_BYTES + 4);
    }

    @Test
    public void shouldRejectControlFlowHeavyBodiesWithoutParsingThem() {
        // each opener weighed as the pre-check does: loop 9, if 3, block 1 (per 27)
        int[] weights = {9, 3, 1};
        byte[][] units = {LOOP, IF, BLOCK};
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        int rejected = 0;
        for (int u = 0; u < units.length; u++) {
            long openersPerBody = (bodyBytes - 2) / units[u].length;
            long work = (long) bodiesAtTheSizeLimit() * bodyBytes * weights[u] * openersPerBody / 27;
            if (work > 2 * WasmModuleInspector.MAX_CONTROL_FLOW_WORK) {
                byte[] module = WasmTestModules.repeatedUnitModule(units[u], bodyBytes, bodiesAtTheSizeLimit());

                assertThat(refusedWithoutParsing(module).getMessage(), containsString("too complex to check"));
                rejected++;
            }
        }
        assertThat("loop-heavy bodies at the limits are always over the bound", rejected >= 1, is(true));
    }

    @Test(timeout = 60000)
    public void shouldCheckALoopHeavyModuleJustUnderTheControlFlowLimitWithinTheBudget() throws Exception {
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        long workPerBody = (long) bodyBytes * (bodyBytes / LOOP.length) / 3;
        int bodies = (int) Math.min(bodiesAtTheSizeLimit(), WasmModuleInspector.MAX_CONTROL_FLOW_WORK / workPerBody);
        byte[] module = WasmTestModules.repeatedUnitModule(LOOP, bodyBytes, Math.max(1, bodies));
        WasmModuleInspector.inspect(module, 256);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // throws TOO_LARGE if the check overruns the default execution budget
            new WasmRuntime(module, 256, 5_000L, pool).validateWithinBudget();
        } finally {
            pool.shutdownNow();
            WasmRuntime.invalidateAll();
        }
    }

    @Test
    public void shouldRejectBranchesOutOfDeeplyNestedBlocksAtTheSizeLimitWithoutParsingThem() {
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        int depth = bodyBytes / 16;
        byte[] body = WasmTestModules.deepBranchTableBody(depth, bodyBytes);
        long workPerBody = (long) body.length * depth / 27;
        int bodies = (int) Math.min(bodiesAtTheSizeLimit(), WasmModuleInspector.MAX_CONTROL_FLOW_WORK / workPerBody);
        // every label but the few in the blocks' own bytes leaves all depth - 1 enclosing blocks, at 2 bytes a label
        long hopsPerBody = (body.length - 3L * depth - 16) / 2 * (depth - 1);
        Assume.assumeTrue("the heap allows a module large enough to cross the branch bound", bodies * hopsPerBody > WasmModuleInspector.MAX_BRANCH_HOPS);
        byte[] module = WasmTestModules.sameBodiesModule(body, bodies);

        assertThat(module.length <= WasmStore.MAX_MODULE_BYTES, is(true));
        assertThat(refusedWithoutParsing(module).getMessage(), containsString("too complex to check"));
    }

    @Test
    public void shouldRejectBodiesClosedBeforeTheirLastByteWithoutParsingThem() {
        // each body closes the function at once, then holds loops
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[]{0x00, 0x0b});
        while (body.size() + 3 <= 1022) {
            body.writeBytes(new byte[]{0x03, 0x40, 0x0b});
        }
        byte[] module = WasmTestModules.sameBodiesModule(body.toByteArray(), 50);

        assertThat(refusedWithoutParsing(module).getMessage(), containsString("function body ends before its last byte"));
    }

    @Test
    public void shouldWeighEachDropAndSelect() {
        byte[] module = WasmTestModules.repeatedOpcodeModule(0x1a, 10_000);
        WasmModuleInspector.Footprint footprint = WasmModuleInspector.inspect(module, 256);

        assertThat(footprint.dropsAndSelects, is(10_000L));
        assertThat(WasmRuntime.parsedWeight(module.length, footprint), is(64L * module.length + 24L * 10_000));
    }

    @Test
    public void shouldHoldAnUnsharedParseAgainstItsBudgetUntilReleased() {
        byte[] module = WasmTestModules.matchModule(WasmTestModules.noLocals(), WasmTestModules.concat(WasmTestModules.i32Const(1), new byte[]{0x0b}));
        long weight = WasmRuntime.parsedWeight(module.length, WasmModuleInspector.inspect(module, 256));
        int permits = WasmRuntime.UnsharedWeight.permitsFor(weight);
        WasmRuntime.UnsharedWeight budget = new WasmRuntime.UnsharedWeight(weight);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            WasmRuntime first = new WasmRuntime(module, 256, 5_000L, pool).markUnshared(budget);
            first.validateWithinBudget();
            assertThat("the first parse holds the whole budget", budget.available(), is(0));

            WasmRuntime second = new WasmRuntime(module, 256, 300L, pool).markUnshared(budget);
            assertThat(validationFailure(second).getReason(), is(WasmRuntime.WasmValidationException.Reason.BUSY));

            first.release();
            first.release();
            assertThat(budget.available(), is(permits));
            WasmRuntime third = new WasmRuntime(module, 256, 5_000L, pool).markUnshared(budget);
            third.validateWithinBudget();
            assertThat(third.callMatch("{}"), is(true));
            third.release();
            assertThat(budget.available(), is(permits));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void shouldWeighDataBytesLessThanCode() {
        byte[] module = WasmTestModules.dataModule(100_000);
        WasmModuleInspector.Footprint footprint = WasmModuleInspector.inspect(module, 256);

        assertThat(footprint.rawBytes, is(100_000L));
        assertThat(WasmRuntime.parsedWeight(module.length, footprint), is(64L * (module.length - 100_000) + 4L * 100_000));
    }

    @Test(timeout = 60000)
    public void shouldCheckABrTableModuleAtTheSizeAndArityLimitsWithinTheBudget() throws Exception {
        // every function at the body limit, full of br_table labels whose target has the most results allowed
        int labels = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES - 16;
        while (WasmTestModules.brTableBodyBytes(labels) > WasmModuleInspector.MAX_FUNCTION_BODY_BYTES) {
            labels--;
        }
        int functions = (WasmStore.MAX_MODULE_BYTES - 1024) / (WasmTestModules.brTableBodyBytes(labels) + 4);
        byte[] module = WasmTestModules.brTableModule(WasmModuleInspector.MAX_FUNCTION_TYPE_ARITY, labels, functions);
        assertThat(module.length <= WasmStore.MAX_MODULE_BYTES, is(true));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // throws TOO_LARGE if the check overruns the default execution budget
            new WasmRuntime(module, 256, 5_000L, pool).validateWithinBudget();
        } finally {
            pool.shutdownNow();
            WasmRuntime.invalidateAll();
        }
    }

    @Test
    public void shouldTruncateALongParserMessage() {
        // under the body limit, but one type error per byte
        byte[] module = WasmTestModules.repeatedOpcodeModule(0x1a, 1_000);

        WasmRuntime.WasmValidationException refused = assertThrows(WasmRuntime.WasmValidationException.class, () -> WasmRuntime.validate(module, null));

        assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.INVALID));
        assertThat(refused.getMessage().length() <= "not a valid WASM module: ".length() + WasmRuntime.MAX_CLIENT_MESSAGE_CHARS + 3, is(true));
        assertThat(refused.getMessage(), org.hamcrest.Matchers.endsWith("..."));
    }

    // --- a call waiting for a permit holds no worker ---

    private static ThreadPoolExecutor oneWorkerPool() {
        return new ThreadPoolExecutor(0, 1, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * One worker, but a submit waits up to 10s for it: a worker that has just run a task is not yet back
     * in {@code getTask()}, and {@link ThreadPoolExecutor.AbortPolicy} would refuse a submit in that gap.
     */
    private static ThreadPoolExecutor oneWorkerHandOffPool() {
        return new ThreadPoolExecutor(0, 1, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), (task, pool) -> {
            try {
                if (!pool.getQueue().offer(task, 10, TimeUnit.SECONDS)) {
                    throw new RejectedExecutionException("no worker took the task within 10s");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RejectedExecutionException(e);
            }
        });
    }

    /** Wait until every task submitted so far has finished and its worker is idle; the test's timeout bounds it. */
    private static void awaitIdle(ThreadPoolExecutor pool, long completed) {
        while ((pool.getActiveCount() > 0 || pool.getCompletedTaskCount() < completed) && !Thread.currentThread().isInterrupted()) {
            Thread.yield();
        }
    }

    private static byte[] alwaysMatchModule() {
        return WasmTestModules.matchModule(WasmTestModules.noLocals(), WasmTestModules.concat(WasmTestModules.i32Const(1), new byte[]{0x0b}));
    }

    /** Holds the parse permit, through an inline parse, until {@code release} is counted down. */
    private static Thread holdParsePermit(CountDownLatch parsing, CountDownLatch release) throws IOException {
        return holdParsePermit(requestModule(), parsing, release);
    }

    /** Holds the parse permit while parsing {@code held}, which it then caches, until {@code release} is counted down. */
    private static Thread holdParsePermit(byte[] held, CountDownLatch parsing, CountDownLatch release) {
        Thread holder = new Thread(() -> new WasmRuntime(held, 256, 0L, null, bytes -> {
            parsing.countDown();
            com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(release);
            return Parser.parse(bytes);
        }).callMatch("{}"));
        holder.start();
        return holder;
    }

    /** Wait, without a fixed delay, until a thread is queued on a semaphore; the test's timeout bounds it. */
    private static void awaitQueued(IntSupplier waiters) {
        while (waiters.getAsInt() < 1 && !Thread.currentThread().isInterrupted()) {
            Thread.yield();
        }
    }

    private static byte[] cachedModule() throws IOException {
        byte[] cached = amountModule();
        assertThat(new WasmRuntime(cached, 256, 0L).callMatch("{\"amount\": 5000}"), is(true));
        return cached;
    }

    @Test(timeout = 30000)
    public void shouldLeaveTheWorkersFreeWhileACallWaitsForTheParsePermit() throws Exception {
        byte[] cached = cachedModule();
        ThreadPoolExecutor pool = oneWorkerHandOffPool();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdParsePermit(parsing, release);
        AtomicBoolean waiterMatched = new AtomicBoolean();
        Thread waiter = new Thread(() -> waiterMatched.set(new WasmRuntime(alwaysMatchModule(), 256, 20_000L, pool).callMatch("{}")));
        try {
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));
            waiter.start();
            awaitQueued(WasmRuntime::parsePermitWaiters);

            assertThat("a call waiting for the parse permit must not take a worker", pool.getTaskCount(), is(0L));
            assertThat("another module's call still gets the only worker", new WasmRuntime(cached, 256, 20_000L, pool).callMatch("{\"amount\": 5000}"), is(true));
        } finally {
            release.countDown();
            holder.join(10_000);
            waiter.join(10_000);
            pool.shutdownNow();
        }
        assertThat("the waiting call parses and runs once the permit is free", waiterMatched.get(), is(true));
    }

    @Test(timeout = 30000)
    public void shouldLeaveTheWorkersFreeWhileACheckWaitsForHeap() throws Exception {
        byte[] cached = cachedModule();
        byte[] module = alwaysMatchModule();
        long weight = WasmRuntime.parsedWeight(module.length, WasmModuleInspector.inspect(module, 256));
        WasmRuntime.UnsharedWeight budget = new WasmRuntime.UnsharedWeight(weight);
        ThreadPoolExecutor pool = oneWorkerHandOffPool();
        WasmRuntime first = new WasmRuntime(module, 256, 5_000L, pool).markUnshared(budget);
        WasmRuntime second = new WasmRuntime(module, 256, 20_000L, pool).markUnshared(budget);
        AtomicLong secondWeight = new AtomicLong(-1);
        Thread checker = new Thread(() -> secondWeight.set(second.validateWithinBudget()));
        try {
            first.validateWithinBudget();
            assertThat("the first check holds the whole budget", budget.available(), is(0));
            awaitIdle(pool, 1);
            checker.start();
            awaitQueued(budget::waiters);

            assertThat("a check waiting for heap must not take a worker", pool.getTaskCount(), is(1L));
            assertThat("another module's call still gets the only worker", new WasmRuntime(cached, 256, 20_000L, pool).callMatch("{\"amount\": 5000}"), is(true));

            first.release();
            checker.join(10_000);
            assertThat("the waiting check runs once the heap is free", secondWeight.get(), is(weight));
        } finally {
            first.release();
            second.release();
            checker.join(10_000);
            pool.shutdownNow();
        }
    }

    @Test(timeout = 30000)
    public void shouldGiveBackTheParsePermitWhenTheModuleWasParsedWhileTheCallWaited() throws Exception {
        byte[] module = alwaysMatchModule();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdParsePermit(module, parsing, release);
        ThreadPoolExecutor pool = oneWorkerHandOffPool();
        AtomicInteger waiterParses = new AtomicInteger();
        AtomicBoolean waiterMatched = new AtomicBoolean();
        Thread waiter = new Thread(() -> waiterMatched.set(new WasmRuntime(module, 256, 20_000L, pool, bytes -> {
            waiterParses.incrementAndGet();
            return Parser.parse(bytes);
        }).callMatch("{}")));
        try {
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));
            waiter.start();
            awaitQueued(WasmRuntime::parsePermitWaiters);
        } finally {
            release.countDown();
            holder.join(10_000);
            waiter.join(10_000);
            pool.shutdownNow();
        }
        assertThat("the waiting call matches", waiterMatched.get(), is(true));
        assertThat("the waiting call used the parse made while it waited", waiterParses.get(), is(0));
        assertThat("a call that found the module cached once it had the permit gives the permit back", WasmRuntime.parsePermitFree(), is(true));
    }

    @Test(timeout = 30000)
    public void shouldFailWithoutTakingAWorkerWhenThePermitIsNotFreeInTime() throws Exception {
        ThreadPoolExecutor pool = oneWorkerPool();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdParsePermit(parsing, release);
        try {
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));

            WasmRuntime.WasmValidationException refused = validationFailure(new WasmRuntime(amountModule(), 256, 300L, pool));
            boolean matched = new WasmRuntime(alwaysMatchModule(), 256, 300L, pool).callMatch("{}");

            assertThat(refused.getReason(), is(WasmRuntime.WasmValidationException.Reason.BUSY));
            assertThat("a call that cannot parse in time fails closed", matched, is(false));
            assertThat("neither wait took a worker", pool.getTaskCount(), is(0L));
        } finally {
            release.countDown();
            holder.join(10_000);
            pool.shutdownNow();
        }
    }

    @Test(timeout = 30000)
    public void shouldGiveBackTheParsePermitWhenNoWorkerStartsTheParse() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        // its only worker is busy, so a parse queued behind it never starts within the budget
        ThreadPoolExecutor queueing = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        ThreadPoolExecutor saturated = oneWorkerPool();
        try {
            queueing.submit(() -> com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(release));
            saturated.submit(() -> com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(release));

            assertThat(new WasmRuntime(alwaysMatchModule(), 256, 300L, queueing).callMatch("{}"), is(false));
            assertThat("a parse that timed out before it started gives the permit back", WasmRuntime.parsePermitFree(), is(true));

            assertThat(new WasmRuntime(alwaysMatchModule(), 256, 20_000L, saturated).callMatch("{}"), is(false));
            assertThat("a parse the saturated pool refused gives the permit back", WasmRuntime.parsePermitFree(), is(true));
        } finally {
            release.countDown();
            queueing.shutdownNow();
            saturated.shutdownNow();
        }
        assertThat(new WasmRuntime(alwaysMatchModule(), 256, 5_000L).callMatch("{}"), is(true));
    }

    // --- every wait ends at the one deadline the budget set ---

    private static final long SHORT_BUDGET_MILLIS = 400L;
    /** Most of {@link #SHORT_BUDGET_MILLIS}, leaving 100 ms for the next step to start before the deadline. */
    private static final long MOST_OF_THE_BUDGET_MILLIS = 300L;
    /** Well under the budget again, which is what a wait given a fresh budget would add. */
    private static final long BUDGET_MARGIN_MILLIS = 200L;

    /** Run {@code action} on another thread {@code millis} after now. */
    private static Thread runAfter(long millis, Runnable action) {
        Thread timer = new Thread(() -> {
            com.google.common.util.concurrent.Uninterruptibles.sleepUninterruptibly(millis, TimeUnit.MILLISECONDS);
            action.run();
        });
        timer.start();
        return timer;
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    @Test(timeout = 30000)
    public void shouldEndAParseAtTheBudgetWhenTheWaitForThePermitTookMostOfIt() throws Exception {
        ThreadPoolExecutor pool = oneWorkerPool();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch parseStarted = new CountDownLatch(1);
        CountDownLatch hang = new CountDownLatch(1);
        Thread holder = holdParsePermit(parsing, release);
        Thread timer = null;
        try {
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));
            WasmRuntime hangingParse = new WasmRuntime(alwaysMatchModule(), 256, SHORT_BUDGET_MILLIS, pool, bytes -> {
                parseStarted.countDown();
                com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(hang);
                return Parser.parse(bytes);
            });

            long start = System.nanoTime();
            timer = runAfter(MOST_OF_THE_BUDGET_MILLIS, release::countDown);
            boolean matched = hangingParse.callMatch("{}");
            long elapsedMillis = millisSince(start);

            assertThat("a parse that hangs fails closed", matched, is(false));
            assertThat("the permit came free within the budget, so the parse started", parseStarted.getCount(), is(0L));
            assertThat("the parse gets only what the wait for the permit left of the budget", elapsedMillis, lessThan(SHORT_BUDGET_MILLIS + BUDGET_MARGIN_MILLIS));
        } finally {
            hang.countDown();
            release.countDown();
            holder.join(10_000);
            if (timer != null) {
                timer.join(10_000);
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS), is(true));
        }
    }

    @Test(timeout = 30000)
    public void shouldEndTheWaitForThePermitAtTheBudgetWhenTheWaitForHeapTookMostOfIt() throws Exception {
        byte[] module = alwaysMatchModule();
        long weight = WasmRuntime.parsedWeight(module.length, WasmModuleInspector.inspect(module, 256));
        WasmRuntime.UnsharedWeight budget = new WasmRuntime.UnsharedWeight(weight);
        ThreadPoolExecutor pool = oneWorkerHandOffPool();
        WasmRuntime first = new WasmRuntime(module, 256, 5_000L, pool).markUnshared(budget);
        WasmRuntime second = new WasmRuntime(module, 256, SHORT_BUDGET_MILLIS, pool).markUnshared(budget);
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = null;
        Thread timer = null;
        try {
            first.validateWithinBudget();
            assertThat("the first check holds the whole budget", budget.available(), is(0));
            holder = holdParsePermit(parsing, release);
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));

            long start = System.nanoTime();
            timer = runAfter(MOST_OF_THE_BUDGET_MILLIS, first::release);
            boolean matched = second.callMatch("{}");
            long elapsedMillis = millisSince(start);

            assertThat("a call that cannot get the parse permit fails closed", matched, is(false));
            assertThat("the heap came free within the budget, so the call went on to wait for the permit", budget.available(), is(0));
            assertThat("the wait for the permit gets only what the wait for heap left of the budget", elapsedMillis, lessThan(SHORT_BUDGET_MILLIS + BUDGET_MARGIN_MILLIS));
        } finally {
            release.countDown();
            if (holder != null) {
                holder.join(10_000);
            }
            if (timer != null) {
                timer.join(10_000);
            }
            first.release();
            second.release();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 30000)
    public void shouldKeepTheInterruptOfACallInterruptedWhileWaitingForThePermit() throws Exception {
        ThreadPoolExecutor pool = oneWorkerPool();
        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdParsePermit(parsing, release);
        AtomicBoolean matched = new AtomicBoolean(true);
        AtomicBoolean interruptKept = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            matched.set(new WasmRuntime(alwaysMatchModule(), 256, 20_000L, pool).callMatch("{}"));
            interruptKept.set(Thread.currentThread().isInterrupted());
        });
        try {
            assertThat(parsing.await(10, TimeUnit.SECONDS), is(true));
            waiter.start();
            awaitQueued(WasmRuntime::parsePermitWaiters);

            waiter.interrupt();
            waiter.join(10_000);

            assertThat("the interrupted call returned", waiter.isAlive(), is(false));
            assertThat("an interrupted call fails closed", matched.get(), is(false));
            assertThat("the call keeps the caller's interrupt", interruptKept.get(), is(true));
            assertThat("the call took no worker", pool.getTaskCount(), is(0L));
        } finally {
            waiter.interrupt();
            release.countDown();
            holder.join(10_000);
            waiter.join(10_000);
            pool.shutdownNow();
        }
    }

    // --- weighted cache ---

    private static WasmRuntime.ParsedModule parsed(byte[] module) {
        return new WasmRuntime.ParsedModule(Parser.parse(module), 0, 0);
    }

    @Test
    public void shouldEvictByWeightAsWellAsByCount() {
        WasmRuntime.ModuleCache cache = new WasmRuntime.ModuleCache(10, 100);
        WasmRuntime.ParsedModule first = parsed(distinctModule(1));
        WasmRuntime.ParsedModule second = parsed(distinctModule(2));
        WasmRuntime.ParsedModule third = parsed(distinctModule(3));

        cache.put("first", first, 40);
        cache.put("second", second, 40);
        cache.put("third", third, 40);

        assertThat(cache.containsKey("first"), is(false));
        assertThat(cache.containsKey("second"), is(true));
        assertThat(cache.containsKey("third"), is(true));
        assertThat(cache.totalWeight(), is(80L));
    }

    @Test
    public void shouldNotCacheAnEntryHeavierThanTheWholeBudget() {
        WasmRuntime.ModuleCache cache = new WasmRuntime.ModuleCache(10, 100);
        cache.put("light", parsed(distinctModule(1)), 10);

        cache.put("heavy", parsed(distinctModule(2)), 101);

        assertThat(cache.containsKey("heavy"), is(false));
        assertThat(cache.containsKey("light"), is(true));
        assertThat(cache.totalWeight(), is(10L));
    }

    @Test
    public void shouldWeighAParsedModuleByItsSizeAndDeclarations() {
        assertThat(WasmRuntime.parsedWeight(1000, new WasmModuleInspector.Footprint(100, 10)), is(64_000L + 800L + 640L));
        assertThat(WasmRuntime.parsedWeight(1000, new WasmModuleInspector.Footprint(100, 10, 500)), is(32_000L + 2_000L + 800L + 640L));
    }
}
