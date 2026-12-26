package org.mockserver.wasm;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Tests for {@link WasmStore} in-memory WASM module storage.
 */
public class WasmStoreTest {

    @Test
    public void shouldStoreAndRetrieveModule() {
        WasmStore store = new WasmStore();
        byte[] bytes = new byte[]{0x00, 0x61, 0x73, 0x6d};
        store.put("test", bytes);
        assertThat(store.get("test"), is(equalTo(bytes)));
    }

    @Test
    public void shouldReturnNullForUnknownModule() {
        WasmStore store = new WasmStore();
        assertThat(store.get("nonexistent"), is(nullValue()));
    }

    @Test
    public void shouldListAllModuleNames() {
        WasmStore store = new WasmStore();
        store.put("mod1", new byte[4]);
        store.put("mod2", new byte[4]);
        assertThat(store.listNames(), containsInAnyOrder("mod1", "mod2"));
    }

    @Test
    public void shouldReportContains() {
        WasmStore store = new WasmStore();
        store.put("present", new byte[4]);
        assertThat(store.contains("present"), is(true));
        assertThat(store.contains("absent"), is(false));
    }

    @Test
    public void shouldRemoveModule() {
        WasmStore store = new WasmStore();
        store.put("temp", new byte[4]);
        store.remove("temp");
        assertThat(store.get("temp"), is(nullValue()));
        assertThat(store.contains("temp"), is(false));
    }

    @Test
    public void shouldResetClearAllModules() {
        WasmStore store = new WasmStore();
        store.put("a", new byte[4]);
        store.put("b", new byte[4]);
        store.reset();
        assertThat(store.listNames(), is(empty()));
    }

    @Test
    public void shouldIgnoreNullName() {
        WasmStore store = new WasmStore();
        store.put(null, new byte[4]);
        assertThat(store.listNames(), is(empty()));
    }

    @Test
    public void shouldIgnoreNullBytes() {
        WasmStore store = new WasmStore();
        store.put("name", null);
        assertThat(store.contains("name"), is(false));
    }

    @Test
    public void shouldReturnNullForNullGet() {
        WasmStore store = new WasmStore();
        assertThat(store.get(null), is(nullValue()));
    }

    @Test
    public void shouldHandleNullContains() {
        WasmStore store = new WasmStore();
        assertThat(store.contains(null), is(false));
    }

    @Test
    public void shouldHandleNullRemove() {
        WasmStore store = new WasmStore();
        store.put("survive", new byte[4]);
        store.remove(null);
        assertThat(store.contains("survive"), is(true));
    }

    @Test
    public void shouldOverwriteExistingModule() {
        WasmStore store = new WasmStore();
        byte[] v1 = new byte[]{1};
        byte[] v2 = new byte[]{2};
        store.put("m", v1);
        store.put("m", v2);
        assertThat(store.get("m"), is(equalTo(v2)));
        assertThat(store.listNames(), hasSize(1));
    }

    @Test
    public void shouldRejectANewModuleOnceTheModuleCountLimitIsReached() {
        WasmStore store = new WasmStore(2, 100, 1000);
        store.put("one", new byte[4]);
        store.put("two", new byte[4]);

        WasmStore.WasmModuleLimitException rejected = assertThrows(WasmStore.WasmModuleLimitException.class,
            () -> store.put("three", new byte[4]));

        assertThat(rejected.getMessage(), containsString("2 modules are already loaded"));
        assertThat(store.listNames(), containsInAnyOrder("one", "two"));
    }

    @Test
    public void shouldReplaceAnExistingModuleWhenTheModuleCountLimitIsReached() {
        WasmStore store = new WasmStore(1, 100, 1000);
        store.put("only", new byte[4]);
        byte[] replacement = new byte[8];

        store.put("only", replacement);

        assertThat(store.get("only"), is(sameInstance(replacement)));
    }

    @Test
    public void shouldRejectAModuleThatWouldTakeTheParsedWeightOverTheLimit() {
        WasmStore store = new WasmStore(10, 100, 1000, 500);
        store.put("a", new byte[4], 300);

        WasmStore.WasmModuleLimitException rejected = assertThrows(WasmStore.WasmModuleLimitException.class,
            () -> store.put("b", new byte[4], 300));

        assertThat(rejected.getMessage(), containsString("-Xmx"));
        assertThat(store.contains("b"), is(false));
        store.put("a", new byte[8], 450);
        store.remove("a");
        store.put("b", new byte[4], 500);
        assertThat(store.contains("b"), is(true));
    }

    @Test
    public void shouldCheckTheParsedWeightBeforeStoring() {
        WasmStore store = new WasmStore(10, 100, 1000, 500);
        store.put("a", new byte[4], 300);

        assertThrows(WasmStore.WasmModuleLimitException.class, () -> store.checkCanStore("b", 4, 300));
        store.checkCanStore("a", 4, 500);
        assertThat(store.contains("b"), is(false));
    }

    @Test
    public void shouldNameTheHeapInSizeLimitMessages() {
        WasmStore store = new WasmStore(10, 100, 150);
        store.put("a", new byte[100]);

        assertThat(assertThrows(WasmStore.WasmModuleLimitException.class, () -> store.put("big", new byte[101])).getMessage(), containsString("-Xmx"));
        assertThat(assertThrows(WasmStore.WasmModuleLimitException.class, () -> store.put("b", new byte[100])).getMessage(), containsString("-Xmx"));
    }

    @Test
    public void shouldRunAnActionOnlyWhileTheSameBytesAreStored() {
        WasmStore store = new WasmStore();
        byte[] first = new byte[]{1};
        byte[] second = new byte[]{1};
        store.put("m", first);
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();

        store.ifStored("m", second, runs::incrementAndGet);
        store.ifStored("m", first, runs::incrementAndGet);
        store.remove("m");
        store.ifStored("m", first, runs::incrementAndGet);

        assertThat(runs.get(), is(1));
    }

    @Test
    public void shouldRejectAModuleOverThePerModuleSizeLimit() {
        WasmStore store = new WasmStore(10, 100, 1000);

        assertThrows(WasmStore.WasmModuleLimitException.class, () -> store.put("big", new byte[101]));

        assertThat(store.contains("big"), is(false));
    }

    @Test
    public void shouldRejectAModuleThatTakesTheStoreOverTheTotalSizeLimit() {
        WasmStore store = new WasmStore(10, 100, 150);
        store.put("first", new byte[100]);

        assertThrows(WasmStore.WasmModuleLimitException.class, () -> store.put("second", new byte[51]));

        assertThat(store.contains("second"), is(false));
        // replacing counts only the difference, and removing frees the space
        store.put("first", new byte[60]);
        store.put("second", new byte[90]);
        store.remove("first");
        store.put("third", new byte[60]);
        assertThat(store.listNames(), containsInAnyOrder("second", "third"));
    }

    @Test
    public void shouldCheckModuleSizeAgainstTheDefaultLimit() {
        WasmStore.checkModuleSize(WasmStore.MAX_MODULE_BYTES);

        assertThrows(WasmStore.WasmModuleLimitException.class, () -> WasmStore.checkModuleSize(WasmStore.MAX_MODULE_BYTES + 1));
    }
}
