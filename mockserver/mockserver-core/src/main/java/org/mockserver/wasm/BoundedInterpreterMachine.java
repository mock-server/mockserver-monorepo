package org.mockserver.wasm;

import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.InterpreterMachine;
import com.dylibso.chicory.runtime.MStack;
import com.dylibso.chicory.runtime.StackFrame;
import com.dylibso.chicory.wasm.ChicoryException;
import com.dylibso.chicory.wasm.WasmModule;
import com.dylibso.chicory.wasm.types.AnnotatedInstruction;
import com.dylibso.chicory.wasm.types.FunctionBody;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.OpCode;
import com.dylibso.chicory.wasm.types.ValType;

import java.util.Deque;

/**
 * The interpreter with a bound on the state live across the call stack: the frames of nested calls and
 * the shared operand stack. Each non-tail call is charged the module's LARGEST frame (see
 * {@link #frameSlots(WasmModule)}), so a tail call, which replaces the current frame with another
 * function's, never holds more than was charged. A call traps, failing the invocation closed, when the
 * charged frames plus the operand stack would pass the budget.
 */
final class BoundedInterpreterMachine extends InterpreterMachine {

    static final int FRAME_OVERHEAD_SLOTS = 16;
    /** slots charged for each level of block nesting a frame can reach */
    static final int SLOTS_PER_NESTED_BLOCK = 3;

    private final long maxFrameSlots;
    private final long frameSlots;
    private long usedFrameSlots;

    BoundedInterpreterMachine(Instance instance, long maxFrameSlots, long frameSlots) {
        super(instance);
        this.maxFrameSlots = maxFrameSlots;
        this.frameSlots = frameSlots;
    }

    /**
     * The budget for a {@code wasmMaxMemoryPages}: one slot (a {@code long} plus its type) is about 16
     * bytes, so this lets frame and operand-stack state use about as much heap as the linear-memory limit.
     */
    static long maxFrameSlots(int maxMemoryPages) {
        return Math.max(1, maxMemoryPages) * 4096L;
    }

    /**
     * The charge for one frame: {@link #FRAME_OVERHEAD_SLOTS} plus the largest, over the functions the module
     * defines, of its parameters and locals (a {@code v128} counts as two) and {@link #SLOTS_PER_NESTED_BLOCK}
     * per level of its deepest block nesting. Computed once per parsed module.
     */
    static long frameSlots(WasmModule module) {
        FunctionBody[] bodies = module.codeSection().functionBodies();
        long largest = 0;
        for (int index = 0; index < bodies.length; index++) {
            FunctionType type = module.functionSection().getFunctionType(index, module.typeSection());
            long slots = ValType.sizeOf(type.params()) + ValType.sizeOf(bodies[index].localTypes())
                + (long) SLOTS_PER_NESTED_BLOCK * maxBlockNesting(bodies[index]);
            largest = Math.max(largest, slots);
        }
        return FRAME_OVERHEAD_SLOTS + largest;
    }

    static int maxBlockNesting(FunctionBody body) {
        int depth = 0;
        int deepest = 0;
        for (AnnotatedInstruction instruction : body.instructions()) {
            OpCode opcode = instruction.opcode();
            if (opcode == OpCode.BLOCK || opcode == OpCode.LOOP || opcode == OpCode.IF || opcode == OpCode.TRY_TABLE) {
                deepest = Math.max(deepest, ++depth);
            } else if (opcode == OpCode.END && depth > 0) {
                depth--;
            }
        }
        return deepest;
    }

    @Override
    protected long[] call(MStack stack, Instance instance, Deque<StackFrame> callStack, int funcId, long[] args, FunctionType callType, boolean popResults) {
        if (usedFrameSlots + frameSlots + stack.size() > maxFrameSlots) {
            throw new ChicoryException("call stack exhausted: frame state would exceed " + maxFrameSlots + " slots");
        }
        usedFrameSlots += frameSlots;
        try {
            return super.call(stack, instance, callStack, funcId, args, callType, popResults);
        } finally {
            usedFrameSlots -= frameSlots;
        }
    }
}
