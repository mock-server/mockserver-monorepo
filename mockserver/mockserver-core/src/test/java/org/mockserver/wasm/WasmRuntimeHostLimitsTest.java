package org.mockserver.wasm;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Host-memory limits that apply while a module runs, beyond linear memory: tables and interpreter frames.
 */
public class WasmRuntimeHostLimitsTest {

    private static String bodyOfLength(int length) {
        return "x".repeat(length);
    }

    @Test
    public void shouldGiveEachCallAFreshTableSoAGrowDoesNotPersist() {
        byte[] module = WasmTestModules.tableGrowModule(10, true);
        WasmRuntime runtime = new WasmRuntime(module, 256, 0L);

        assertThat("first call sees an empty table", runtime.callMatch("{}"), is(true));
        assertThat("a grow in an earlier call must not reach the cached module", runtime.callMatch("{}"), is(true));
    }

    @Test
    public void shouldCapTableGrowthRelativeToTheMemoryLimit() {
        int overOnePageCap = (int) new WasmModuleInspector.Limits(1).maxTableElements + 1;
        byte[] module = WasmTestModules.tableGrowModule(overOnePageCap, false);

        assertThat("the grow fails under a one-page limit", new WasmRuntime(module, 1, 0L).callMatch("{}"), is(false));
        assertThat("the same grow succeeds under a larger limit", new WasmRuntime(module, 256, 0L).callMatch("{}"), is(true));
    }

    @Test
    public void shouldBoundTheFrameStateOfARecursiveModule() {
        // each frame holds 1000 locals; a one-page limit allows only a few such frames
        byte[] module = WasmTestModules.recursiveModule(1_000);
        String deep = bodyOfLength(64);

        assertThat("recursion past the frame budget traps and fails closed", new WasmRuntime(module, 1, 0L).callMatch(deep), is(false));
        assertThat("the same recursion fits a larger limit", new WasmRuntime(module, 256, 0L).callMatch(deep), is(true));
    }

    @Test
    public void shouldCountTheOperandStackAgainstTheFrameBudget() {
        // tiny frames, but each leaves 100 values on the shared operand stack across its call
        byte[] module = WasmTestModules.operandStackRecursiveModule(100);
        String deep = bodyOfLength(64);

        assertThat("operand-stack growth past the budget traps and fails closed", new WasmRuntime(module, 1, 0L).callMatch(deep), is(false));
        assertThat("the same recursion fits a larger limit", new WasmRuntime(module, 256, 0L).callMatch(deep), is(true));
    }

    @Test
    public void shouldChargeAFrameSwappedInByATailCall() {
        // match has no locals and tail-calls a function with 1000 locals, which calls match again
        byte[] module = WasmTestModules.tailCallModule(1_000);
        String deep = bodyOfLength(64);

        assertThat("frames reached through tail calls are charged and trap past the budget", new WasmRuntime(module, 1, 0L).callMatch(deep), is(false));
        assertThat("the same recursion fits a larger limit", new WasmRuntime(module, 256, 0L).callMatch(deep), is(true));
    }

    @Test
    public void shouldChargeTheBlockNestingOfAFrame() {
        // no locals, but the recursive call sits inside 200 nested blocks
        byte[] module = WasmTestModules.nestedRecursiveModule(200);
        String deep = bodyOfLength(64);

        assertThat("deeply nested frames are charged and trap past the budget", new WasmRuntime(module, 1, 0L).callMatch(deep), is(false));
        assertThat("the same recursion fits a larger limit", new WasmRuntime(module, 256, 0L).callMatch(deep), is(true));
    }

    @Test
    public void shouldChargeAV128LocalAsTwoSlots() {
        byte[] withV128 = WasmTestModules.matchModule(new byte[]{0x01, 0x0a, 0x7b}, new byte[]{0x41, 0x01, 0x0b});
        byte[] withI64 = WasmTestModules.matchModule(new byte[]{0x01, 0x0a, 0x7e}, new byte[]{0x41, 0x01, 0x0b});

        assertThat(BoundedInterpreterMachine.frameSlots(com.dylibso.chicory.wasm.Parser.parse(withV128)), is(16L + 2 + 20));
        assertThat(BoundedInterpreterMachine.frameSlots(com.dylibso.chicory.wasm.Parser.parse(withI64)), is(16L + 2 + 10));
    }
}
