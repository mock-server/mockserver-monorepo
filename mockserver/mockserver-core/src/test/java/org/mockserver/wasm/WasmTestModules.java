package org.mockserver.wasm;

import java.io.ByteArrayOutputStream;

/**
 * Builds small WASM binaries for tests, so hostile shapes need no toolchain. Every module built by
 * {@link #matchModule} has one function of type {@code (i32, i32) -> i32}, exported as {@code match},
 * and one exported memory of one page.
 */
public final class WasmTestModules {

    private static final byte[] HEADER = {0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00};

    private WasmTestModules() {
    }

    static void unsigned(ByteArrayOutputStream out, long value) {
        do {
            int b = (int) (value & 0x7f);
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (value != 0);
    }

    static void signed(ByteArrayOutputStream out, long value) {
        boolean more = true;
        while (more) {
            int b = (int) (value & 0x7f);
            value >>= 7;
            if ((value == 0 && (b & 0x40) == 0) || (value == -1 && (b & 0x40) != 0)) {
                more = false;
            } else {
                b |= 0x80;
            }
            out.write(b);
        }
    }

    static byte[] section(int id, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(id);
        unsigned(out, body.length);
        out.writeBytes(body);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] i32Const(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x41);
        signed(out, value);
        return out.toByteArray();
    }

    /** A locals declaration: {@code groups} groups of {@code perGroup} i64 locals. */
    static byte[] locals(int groups, int perGroup) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, groups);
        for (int i = 0; i < groups; i++) {
            unsigned(out, perGroup);
            out.write(0x7e);
        }
        return out.toByteArray();
    }

    static byte[] noLocals() {
        return new byte[]{0x00};
    }

    /** A table section of {@code count} funcref tables, each with the given initial size and no maximum. */
    static byte[] tables(int count, long initial) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, count);
        for (int i = 0; i < count; i++) {
            out.write(0x70);
            out.write(0x00);
            unsigned(out, initial);
        }
        return section(4, out.toByteArray());
    }

    static byte[] globals(int count) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, count);
        for (int i = 0; i < count; i++) {
            out.write(0x7f);
            out.write(0x00);
            out.writeBytes(i32Const(0));
            out.write(0x0b);
        }
        return section(6, out.toByteArray());
    }

    /** One active element segment for table 0 at offset 0 holding {@code entries} references to function 0. */
    static byte[] elements(int entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, 1);
        out.write(0x00);
        out.writeBytes(i32Const(0));
        out.write(0x0b);
        unsigned(out, entries);
        for (int i = 0; i < entries; i++) {
            out.write(0x00);
        }
        return section(9, out.toByteArray());
    }

    /**
     * A module whose {@code match} function has the given locals declaration and body (which must leave
     * one i32 and end with {@code 0x0b}). The extra sections keep section order: {@code beforeMemory} for a
     * table section, {@code afterMemory} for a global section, {@code afterExport} for an element section.
     */
    static byte[] matchModule(byte[] beforeMemory, byte[] afterMemory, byte[] afterExport, byte[] localsDeclaration, byte[] body) {
        byte[] types = section(1, new byte[]{0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f});
        byte[] functions = section(3, new byte[]{0x01, 0x00});
        byte[] memory = section(5, new byte[]{0x01, 0x00, 0x01});
        byte[] exports = section(7, new byte[]{0x02, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x05, 0x6d, 0x61, 0x74, 0x63, 0x68, 0x00, 0x00});
        byte[] functionBody = concat(localsDeclaration, body);
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        unsigned(code, 1);
        unsigned(code, functionBody.length);
        code.writeBytes(functionBody);
        return concat(HEADER, types, functions, beforeMemory, memory, afterMemory, exports, afterExport, section(10, code.toByteArray()));
    }

    static byte[] matchModule(byte[] localsDeclaration, byte[] body) {
        return matchModule(new byte[0], new byte[0], new byte[0], localsDeclaration, body);
    }

    /** {@code match(ptr, len)} returns 1, declaring {@code localCount} i64 locals in one function. */
    public static byte[] manyLocalsModule(int groups, int perGroup) {
        return matchModule(locals(groups, perGroup), concat(i32Const(1), new byte[]{0x0b}));
    }

    /**
     * {@code match(ptr, len)} recurses {@code len} times (with {@code localCount} i64 locals per frame) and
     * then returns 1.
     */
    static byte[] recursiveModule(int localCount) {
        byte[] body = {
            0x20, 0x01, 0x45, 0x04, 0x7f,        // local.get 1; i32.eqz; if (result i32)
            0x41, 0x01,                          //   i32.const 1
            0x05,                                // else
            0x20, 0x00, 0x20, 0x01, 0x41, 0x01, 0x6b, 0x10, 0x00, // match(ptr, len - 1)
            0x0b, 0x0b                           // end; end
        };
        return matchModule(locals(1, localCount), body);
    }

    /**
     * {@code match} grows a table (declared with no elements and no maximum) by {@code growBy}.
     * {@code reportStartedEmpty} returns whether the table was empty before the grow; otherwise it returns
     * whether the grow succeeded.
     */
    static byte[] tableGrowModule(int growBy, boolean reportStartedEmpty) {
        byte[] grow = concat(new byte[]{(byte) 0xd0, 0x70}, i32Const(growBy), new byte[]{(byte) 0xfc, 0x0f, 0x00});
        byte[] body = reportStartedEmpty
            ? concat(new byte[]{(byte) 0xfc, 0x10, 0x00, 0x45}, grow, new byte[]{0x1a, 0x0b})
            : concat(grow, i32Const(-1), new byte[]{0x47, 0x0b});
        return matchModule(tables(1, 0), new byte[0], new byte[0], noLocals(), body);
    }

    /** The body of {@link #recursiveModule}, without its final {@code end}: leaves one i32. */
    private static final byte[] RECURSE = {
        0x20, 0x01, 0x45, 0x04, 0x7f,        // local.get 1; i32.eqz; if (result i32)
        0x41, 0x01,                          //   i32.const 1
        0x05,                                // else
        0x20, 0x00, 0x20, 0x01, 0x41, 0x01, 0x6b, 0x10, 0x00, // match(ptr, len - 1)
        0x0b                                 // end
    };

    /**
     * Like {@link #recursiveModule} with no locals, but each frame leaves {@code operands} values on the
     * shared operand stack across its recursive call.
     */
    static byte[] operandStackRecursiveModule(int operands) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < operands; i++) {
            body.writeBytes(i32Const(0));
        }
        body.writeBytes(RECURSE);
        for (int i = 0; i < operands; i++) {
            body.write(0x6a);
        }
        body.write(0x0b);
        return matchModule(noLocals(), body.toByteArray());
    }

    /**
     * Two functions of type {@code (i32, i32) -> i32}: {@code match} (no locals) tail-calls the second, which
     * has {@code localCount} i64 locals and recurses {@code len} times through a normal call of {@code match}.
     */
    static byte[] tailCallModule(int localCount) {
        byte[] types = section(1, new byte[]{0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f});
        byte[] functions = section(3, new byte[]{0x02, 0x00, 0x00});
        byte[] memory = section(5, new byte[]{0x01, 0x00, 0x01});
        byte[] exports = section(7, new byte[]{0x02, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x05, 0x6d, 0x61, 0x74, 0x63, 0x68, 0x00, 0x00});
        byte[] tail = concat(noLocals(), new byte[]{0x20, 0x00, 0x20, 0x01, 0x12, 0x01, 0x0b});
        byte[] recurse = concat(locals(1, localCount), RECURSE, new byte[]{0x0b});
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        unsigned(code, 2);
        unsigned(code, tail.length);
        code.writeBytes(tail);
        unsigned(code, recurse.length);
        code.writeBytes(recurse);
        return concat(HEADER, types, functions, memory, exports, section(10, code.toByteArray()));
    }

    /** Like {@link #recursiveModule} with no locals, but the recursive call sits inside {@code depth} nested blocks. */
    static byte[] nestedRecursiveModule(int depth) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < depth; i++) {
            body.write(0x02);
            body.write(0x7f);
        }
        body.writeBytes(RECURSE);
        for (int i = 0; i < depth; i++) {
            body.write(0x0b);
        }
        body.write(0x0b);
        return matchModule(noLocals(), body.toByteArray());
    }

    /** A module whose {@code match} allocates a GC struct with {@code struct.new} on every call, then returns 1. */
    public static byte[] gcStructModule() {
        byte[] types = section(1, new byte[]{0x02, 0x5f, 0x01, 0x7f, 0x00, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f});
        byte[] functions = section(3, new byte[]{0x01, 0x01});
        byte[] memory = section(5, new byte[]{0x01, 0x00, 0x01});
        byte[] exports = section(7, new byte[]{0x02, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x05, 0x6d, 0x61, 0x74, 0x63, 0x68, 0x00, 0x00});
        byte[] body = {0x00, 0x41, 0x00, (byte) 0xfb, 0x00, 0x00, 0x1a, 0x41, 0x01, 0x0b};
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        unsigned(code, 1);
        unsigned(code, body.length);
        code.writeBytes(body);
        return concat(HEADER, types, functions, memory, exports, section(10, code.toByteArray()));
    }

    private static final byte[] MATCH_EXPORTS = {0x02, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x05, 0x6d, 0x61, 0x74, 0x63, 0x68, 0x00, 0x00};

    /** Type 0 is {@code match}'s {@code (i32, i32) -> i32}; type 1 is {@code () -> (i32 x results)}. */
    private static byte[] typesWithMultiResult(int results) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{0x02, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, 0x60, 0x00});
        unsigned(out, results);
        for (int i = 0; i < results; i++) {
            out.write(0x7f);
        }
        return section(1, out.toByteArray());
    }

    private static byte[] codeSection(byte[]... bodies) {
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        unsigned(code, bodies.length);
        for (byte[] body : bodies) {
            unsigned(code, body.length);
            code.writeBytes(body);
        }
        return section(10, code.toByteArray());
    }

    private static byte[] functionSection(int... types) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, types.length);
        for (int type : types) {
            unsigned(out, type);
        }
        return section(3, out.toByteArray());
    }

    /** {@code match} calls a function returning {@code results} values {@code calls} times, then returns. */
    static byte[] multiResultCallsModule(int results, int calls) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x00);
        for (int i = 0; i < calls; i++) {
            body.write(0x10);
            body.write(0x01);
        }
        body.write(0x0f);
        body.write(0x0b);
        ByteArrayOutputStream callee = new ByteArrayOutputStream();
        callee.write(0x00);
        for (int i = 0; i < results; i++) {
            callee.writeBytes(i32Const(0));
        }
        callee.write(0x0b);
        return concat(HEADER, typesWithMultiResult(results), functionSection(0, 1), section(5, new byte[]{0x01, 0x00, 0x01}),
            section(7, MATCH_EXPORTS), codeSection(body.toByteArray(), callee.toByteArray()));
    }

    /** {@code match} is {@code count} repetitions of a one-byte {@code opcode} (such as drop) on an empty stack. */
    static byte[] repeatedOpcodeModule(int opcode, int count) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            body.write(opcode);
        }
        body.writeBytes(i32Const(1));
        body.write(0x0b);
        return matchModule(noLocals(), body.toByteArray());
    }

    /**
     * {@code functions} copies of {@code match}, each a block whose type has {@code results} results holding
     * a {@code br_table} of {@code labels} labels, then a return.
     */
    static byte[] brTableModule(int results, int labels, int functions) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x00);
        body.write(0x02);
        body.write(0x01);
        body.write(0x00);
        body.write(0x0e);
        unsigned(body, labels);
        for (int i = 0; i < labels; i++) {
            body.write(0x00);
        }
        body.write(0x00);
        body.write(0x0b);
        body.write(0x0f);
        body.write(0x0b);
        byte[][] bodies = new byte[functions][];
        int[] types = new int[functions];
        for (int i = 0; i < functions; i++) {
            bodies[i] = body.toByteArray();
        }
        return concat(HEADER, typesWithMultiResult(results), functionSection(types), section(5, new byte[]{0x01, 0x00, 0x01}),
            section(7, MATCH_EXPORTS), codeSection(bodies));
    }

    /** The size of one {@link #brTableModule} function body holding {@code labels} labels. */
    static int brTableBodyBytes(int labels) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        unsigned(out, labels);
        return 9 + out.size() + labels;
    }

    /** A type section of {@code depth} function types, each declaring the ones before it as supertypes. */
    static byte[] supertypeChainModule(int depth) {
        ByteArrayOutputStream types = new ByteArrayOutputStream();
        unsigned(types, depth);
        for (int k = 0; k < depth; k++) {
            types.write(0x50);
            int supers = Math.min(k, 2);
            unsigned(types, supers);
            for (int s = 1; s <= supers; s++) {
                unsigned(types, k - s);
            }
            types.writeBytes(new byte[]{0x60, 0x00, 0x00});
        }
        return concat(HEADER, section(1, types.toByteArray()));
    }

    /** Two recursive groups of {@code size} identical function types each. */
    static byte[] recursiveGroupPairModule(int size) {
        ByteArrayOutputStream types = new ByteArrayOutputStream();
        unsigned(types, 2);
        for (int group = 0; group < 2; group++) {
            types.write(0x4e);
            unsigned(types, size);
            for (int i = 0; i < size; i++) {
                types.writeBytes(new byte[]{0x60, 0x00, 0x00});
            }
        }
        return concat(HEADER, section(1, types.toByteArray()));
    }

    /**
     * Two parallel chains of {@code depth} function types, each taking two references to the previous type in
     * its chain, and a function that assigns a reference to the last of one chain to a local of the other.
     */
    static byte[] typedReferenceChainsModule(int depth) {
        ByteArrayOutputStream types = new ByteArrayOutputStream();
        unsigned(types, 2L * (depth + 1));
        for (int k = 0; k <= depth; k++) {
            for (int chain = 0; chain < 2; chain++) {
                types.write(0x60);
                if (k == 0) {
                    types.write(0x00);
                } else {
                    types.write(0x02);
                    for (int i = 0; i < 2; i++) {
                        types.write(0x63);
                        signed(types, 2L * (k - 1) + chain);
                    }
                }
                types.write(0x00);
            }
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(new byte[]{0x02, 0x01, 0x63});
        signed(body, 2L * depth);
        body.writeBytes(new byte[]{0x01, 0x63});
        signed(body, 2L * depth + 1);
        body.writeBytes(new byte[]{0x20, 0x00, 0x21, 0x01, 0x0b});
        return concat(HEADER, section(1, types.toByteArray()), functionSection(0), codeSection(body.toByteArray()));
    }

    /** {@code functions} copies of {@code match}, each declaring {@code localsPerFunction} i64 locals. */
    static byte[] manyFunctionsWithLocalsModule(int functions, int localsPerFunction) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x01);
        unsigned(body, localsPerFunction);
        body.write(0x7e);
        body.writeBytes(i32Const(1));
        body.write(0x0b);
        byte[][] bodies = new byte[functions][];
        for (int i = 0; i < functions; i++) {
            bodies[i] = body.toByteArray();
        }
        return concat(HEADER, section(1, new byte[]{0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f}), functionSection(new int[functions]),
            codeSection(bodies));
    }

    /** {@code count} empty custom sections named {@code c}, before {@link #matchModule}'s sections. */
    static byte[] customSectionsModule(int count) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(HEADER);
        for (int i = 0; i < count; i++) {
            out.writeBytes(new byte[]{0x00, 0x02, 0x01, 'c'});
        }
        byte[] match = matchModule(noLocals(), concat(i32Const(1), new byte[]{0x0b}));
        out.write(match, HEADER.length, match.length - HEADER.length);
        return out.toByteArray();
    }

    /**
     * {@code bodies} functions of type {@code () -> ()}, each {@code unit} repeated to fill at most
     * {@code bodyBytes} bytes.
     */
    static byte[] repeatedUnitModule(byte[] unit, int bodyBytes, int bodies) {
        return repeatedUnitModule(noLocals(), unit, bodyBytes, bodies);
    }

    /** {@link #repeatedUnitModule(byte[], int, int)} with each body declaring {@code localsDeclaration}. */
    static byte[] repeatedUnitModule(byte[] localsDeclaration, byte[] unit, int bodyBytes, int bodies) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(localsDeclaration);
        while (body.size() + unit.length + 1 <= bodyBytes) {
            body.writeBytes(unit);
        }
        body.write(0x0b);
        byte[][] all = new byte[bodies][];
        int[] types = new int[bodies];
        for (int i = 0; i < bodies; i++) {
            all[i] = body.toByteArray();
            types[i] = 1;
        }
        return concat(HEADER, section(1, new byte[]{0x02, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, 0x60, 0x00, 0x00}),
            functionSection(types), codeSection(all));
    }

    /**
     * One function of type {@code () -> ()} whose body (local declarations included) is {@code body}, with a
     * memory, five tags and a passive data segment.
     */
    static byte[] singleBodyModule(byte[] body) {
        return concat(HEADER, section(1, new byte[]{0x01, 0x60, 0x00, 0x00}), functionSection(0),
            section(5, new byte[]{0x01, 0x00, 0x01}), section(13, new byte[]{0x05, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00}),
            section(12, new byte[]{0x01}), codeSection(body),
            section(11, new byte[]{0x01, 0x01, 0x00}));
    }

    /**
     * A body of {@code depth} nested blocks around {@code i32.const 0} and a {@code br_table} whose labels all
     * leave every block, as long as fits in {@code bodyBytes}.
     */
    static byte[] deepBranchTableBody(int depth, int bodyBytes) {
        ByteArrayOutputStream label = new ByteArrayOutputStream();
        unsigned(label, depth - 1);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x00);
        for (int i = 0; i < depth; i++) {
            body.writeBytes(new byte[]{0x02, 0x40});
        }
        body.writeBytes(new byte[]{0x41, 0x00, 0x0e});
        int labels = (bodyBytes - body.size() - depth - 1 - 5) / label.size() - 1;
        unsigned(body, labels);
        for (int i = 0; i <= labels; i++) {
            body.writeBytes(label.toByteArray());
        }
        for (int i = 0; i <= depth; i++) {
            body.write(0x0b);
        }
        return body.toByteArray();
    }

    /** {@code count} functions of type {@code () -> ()}, each with {@code body} (local declarations included). */
    static byte[] sameBodiesModule(byte[] body, int count) {
        byte[][] all = new byte[count][];
        int[] types = new int[count];
        for (int i = 0; i < count; i++) {
            all[i] = body;
        }
        return concat(HEADER, section(1, new byte[]{0x01, 0x60, 0x00, 0x00}), functionSection(types), codeSection(all));
    }

    /** The {@link WasmRuntime#UNSHARED_WEIGHT} permits free now, and when nothing holds any. */
    public static int unsharedWeightAvailable() {
        return WasmRuntime.UNSHARED_WEIGHT.available();
    }

    public static int unsharedWeightTotal() {
        return WasmRuntime.UnsharedWeight.permitsFor(WasmRuntime.MODULE_CACHE_MAX_WEIGHT);
    }

    /** {@link #matchModule} with a passive data segment of {@code dataBytes} bytes. */
    static byte[] dataModule(int dataBytes) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.write(0x01);
        data.write(0x01);
        unsigned(data, dataBytes);
        data.writeBytes(new byte[dataBytes]);
        return concat(matchModule(noLocals(), concat(i32Const(1), new byte[]{0x0b})), section(11, data.toByteArray()));
    }
}
