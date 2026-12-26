package org.mockserver.wasm;

import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import com.dylibso.chicory.wasm.types.AnnotatedInstruction;
import com.dylibso.chicory.wasm.types.OpCode;
import com.dylibso.chicory.wasm.types.WasmEncoding;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.wasm.WasmTestModules.concat;
import static org.mockserver.wasm.WasmTestModules.elements;
import static org.mockserver.wasm.WasmTestModules.globals;
import static org.mockserver.wasm.WasmTestModules.i32Const;
import static org.mockserver.wasm.WasmTestModules.matchModule;
import static org.mockserver.wasm.WasmTestModules.noLocals;
import static org.mockserver.wasm.WasmTestModules.section;
import static org.mockserver.wasm.WasmTestModules.singleBodyModule;
import static org.mockserver.wasm.WasmTestModules.tables;
import static org.mockserver.wasm.WasmTestModules.unsigned;

public class WasmModuleInspectorTest {

    private static final byte[] RETURN_ONE = concat(i32Const(1), new byte[]{0x0b});

    private static String rejection(byte[] module, int maxMemoryPages) {
        return assertThrows(WasmModuleInspector.RejectedException.class, () -> WasmModuleInspector.inspect(module, maxMemoryPages)).getMessage();
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = WasmModuleInspectorTest.class.getResourceAsStream("/org/mockserver/wasm/" + name)) {
            return in.readAllBytes();
        }
    }

    @Test
    public void shouldAcceptTheBundledExampleModules() throws IOException {
        for (String name : new String[]{"amount-over-1000.wasm", "match-request.wasm", "match-request-v2.wasm", "shape-response.wasm"}) {
            byte[] module = resource(name);

            WasmModuleInspector.inspect(module, 1);
            Parser.parse(module);
        }
    }

    @Test
    public void shouldAcceptModulesJustInsideEachLimit() {
        WasmModuleInspector.Limits limits = new WasmModuleInspector.Limits(1);

        WasmModuleInspector.inspect(matchModule(WasmTestModules.locals(1, (int) limits.maxFunctionLocals), RETURN_ONE), 1);
        WasmModuleInspector.inspect(matchModule(tables(WasmModuleInspector.MAX_TABLES, limits.maxTableElements / WasmModuleInspector.MAX_TABLES), new byte[0], new byte[0], noLocals(), RETURN_ONE), 1);
        WasmModuleInspector.inspect(matchModule(new byte[0], globals((int) limits.maxGlobals), new byte[0], noLocals(), RETURN_ONE), 1);
        WasmModuleInspector.inspect(matchModule(tables(1, 1), new byte[0], elements((int) limits.maxElementEntries), noLocals(), RETURN_ONE), 1);
    }

    @Test
    public void shouldRejectTooManyLocalsInOneFunctionAcrossGroups() {
        // each group is under chicory's own per-group limit; their sum is not
        byte[] module = WasmTestModules.manyLocalsModule(3, 40_000);

        assertThat(rejection(module, 65536), containsString("locals in one function"));
    }

    @Test
    public void shouldRejectTooManyLocalsAcrossTheModule() {
        WasmModuleInspector.Limits limits = new WasmModuleInspector.Limits(1);
        int bodies = (int) (limits.maxModuleLocals / limits.maxFunctionLocals) + 1;
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        unsigned(code, bodies);
        byte[] body = concat(WasmTestModules.locals(1, (int) limits.maxFunctionLocals), RETURN_ONE);
        for (int i = 0; i < bodies; i++) {
            unsigned(code, body.length);
            code.writeBytes(body);
        }
        byte[] module = concat(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00}, section(10, code.toByteArray()));

        assertThat(rejection(module, 1), containsString("locals in the module"));
    }

    @Test
    public void shouldRejectTooManyTables() {
        byte[] module = matchModule(tables(WasmModuleInspector.MAX_TABLES + 1, 0), new byte[0], new byte[0], noLocals(), RETURN_ONE);

        assertThat(rejection(module, 65536), containsString("tables"));
    }

    @Test
    public void shouldRejectALargeInitialTable() {
        byte[] module = matchModule(tables(1, new WasmModuleInspector.Limits(1).maxTableElements + 1), new byte[0], new byte[0], noLocals(), RETURN_ONE);

        assertThat(rejection(module, 1), containsString("initial table elements"));
    }

    @Test
    public void shouldRejectTooManyGlobals() {
        byte[] module = matchModule(new byte[0], globals((int) new WasmModuleInspector.Limits(1).maxGlobals + 1), new byte[0], noLocals(), RETURN_ONE);

        assertThat(rejection(module, 1), containsString("globals"));
    }

    @Test
    public void shouldRejectTooManyElementEntries() {
        byte[] module = matchModule(tables(1, 1), new byte[0], elements((int) new WasmModuleInspector.Limits(1).maxElementEntries + 1), noLocals(), RETURN_ONE);

        assertThat(rejection(module, 1), containsString("element segment entries"));
    }

    @Test
    public void shouldScaleTheLimitsWithTheMemoryLimit() {
        byte[] module = matchModule(new byte[0], globals(2_000), new byte[0], noLocals(), RETURN_ONE);

        assertThat(rejection(module, 1), containsString("globals"));
        WasmModuleInspector.inspect(module, 2);
    }

    @Test
    public void shouldRejectStructuralDamageWithoutReadingPastTheEnd() {
        assertThat(rejection(null, 1), is("WASM module is empty"));
        assertThat(rejection("garbage!".getBytes(java.nio.charset.StandardCharsets.UTF_8), 1), is("missing the WASM magic number"));
        assertThat(rejection(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x7f}, 1), containsString("runs past the end"));
        assertThat(rejection(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x1f}, 1), containsString("integer"));
        // a code section claiming a huge count of bodies in two bytes
        assertThat(rejection(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x0a, 0x03, (byte) 0xff, (byte) 0xff, 0x03}, 1), containsString("function bodies in 0 bytes"));
        // a function body that claims more bytes than its section
        assertThat(rejection(new byte[]{0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x0a, 0x02, 0x01, 0x7f}, 1), containsString("function body of 127 bytes"));
    }

    @Test
    public void shouldReportTheFootprintOfTheDeclarations() {
        byte[] module = matchModule(tables(1, 4), new byte[0], elements(3), WasmTestModules.locals(2, 5), RETURN_ONE);

        WasmModuleInspector.Footprint footprint = WasmModuleInspector.inspect(module, 1);

        assertThat(footprint.totalLocals, is(10L));
        assertThat(footprint.totalElementEntries, is(3L));
    }

    // --- vector counts and byte lengths larger than their section ---

    private static final byte[] HEADER = {0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00};
    private static final long HUGE = 0x7fff_fff0L;

    private static byte[] bytes(Object... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object part : parts) {
            if (part instanceof Long) {
                unsigned(out, (Long) part);
            } else if (part instanceof byte[]) {
                out.writeBytes((byte[]) part);
            } else {
                out.write((Integer) part);
            }
        }
        return out.toByteArray();
    }

    private static String sectionRejection(int id, Object... body) {
        return rejection(concat(HEADER, section(id, bytes(body))), 256);
    }

    @Test
    public void shouldRejectACustomSectionNameLongerThanItsSection() {
        assertThat(sectionRejection(0, HUGE), containsString("section name of " + HUGE + " bytes runs past its section"));
    }

    @Test
    public void shouldRejectANameInTheNameSectionLongerThanItsSubsection() {
        byte[] functionNames = bytes(1L, 0L, HUGE);
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 1, (long) functionNames.length, functionNames), containsString("name of " + HUGE + " bytes"));
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 1, HUGE), containsString("name subsection"));
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 2, (long) bytes(HUGE).length, HUGE), containsString("name groups"));
    }

    @Test
    public void shouldRejectTypeCountsLargerThanTheTypeSection() {
        assertThat(sectionRejection(1, HUGE), containsString("types in"));
        assertThat(sectionRejection(1, 1L, 0x60, HUGE), containsString("function parameters"));
        assertThat(sectionRejection(1, 1L, 0x60, 0L, HUGE), containsString("function results"));
        assertThat(sectionRejection(1, 1L, 0x4e, HUGE), containsString("types in a recursive group"));
        assertThat(sectionRejection(1, 1L, 0x50, HUGE), containsString("supertypes"));
        assertThat(sectionRejection(1, 1L, 0x5f, HUGE), containsString("GC struct and array types are not supported"));
    }

    @Test
    public void shouldRejectImportAndExportCountsAndNamesLargerThanTheirSection() {
        assertThat(sectionRejection(2, HUGE), containsString("imports"));
        assertThat(sectionRejection(2, 1L, HUGE), containsString("name of " + HUGE + " bytes"));
        assertThat(sectionRejection(2, 1L, 0L, HUGE), containsString("name of " + HUGE + " bytes"));
        assertThat(sectionRejection(7, HUGE), containsString("exports"));
        assertThat(sectionRejection(7, 1L, HUGE), containsString("name of " + HUGE + " bytes"));
    }

    @Test
    public void shouldRejectDataCountsAndLengthsLargerThanTheDataSection() {
        assertThat(sectionRejection(11, HUGE), containsString("data segments"));
        assertThat(sectionRejection(11, 1L, 1L, HUGE), containsString("data segment bytes"));
        assertThat(sectionRejection(11, 1L, 0L, i32Const(0), 0x0b, HUGE), containsString("data segment bytes"));
    }

    @Test
    public void shouldRejectOtherVectorCountsLargerThanTheirSection() {
        for (int id : new int[]{3, 4, 6, 9, 10, 13}) {
            assertThat("section " + id, sectionRejection(id, HUGE), containsString("in "));
        }
    }

    @Test
    public void shouldWalkSectionsChicoryAcceptsWithoutRejectingThem() {
        // a recursive group holding a function type, a function type, an import, an export and a passive data segment
        byte[] types = section(1, bytes(2L, 0x4e, 1L, 0x60, 0L, 0L, 0x60, 1L, 0x7f, 1L, 0x7f));
        byte[] imports = section(2, bytes(1L, 3L, new byte[]{'e', 'n', 'v'}, 1L, new byte[]{'f'}, 0L, 1L));
        byte[] functions = section(3, bytes(1L, 1L));
        byte[] exports = section(7, bytes(1L, 1L, new byte[]{'g'}, 0L, 1L));
        byte[] dataCount = section(12, bytes(1L));
        byte[] code = section(10, bytes(1L, 4L, 0L, 0x20, 0x00, 0x0b));
        byte[] data = section(11, bytes(1L, 1L, 3L, new byte[]{1, 2, 3}));
        byte[] names = section(0, bytes(4L, new byte[]{'n', 'a', 'm', 'e'}, 1, 5L, 1L, 1L, 2L, new byte[]{'f', 'g'}));
        byte[] module = concat(HEADER, types, imports, functions, exports, dataCount, code, data, names);

        Parser.parse(module);
        WasmModuleInspector.inspect(module, 1);
    }

    // --- fields the parser reads as LEB128 must be single-byte known codes ---

    @Test
    public void shouldRejectAnOverlongOrUnknownValueTypeInAFunctionType() {
        // 0xff 0x00 is an overlong encoding of i32 (0x7f)
        assertThat(sectionRejection(1, 1L, 0x60, 1L, 0xff, 0x00, 0L), containsString("unsupported value type 0xff"));
        assertThat(sectionRejection(1, 1L, 0x60, 1L, 0x40, 0L), containsString("unsupported value type 0x40"));
        assertThat(sectionRejection(1, 1L, 0x60, 0L, 1L, 0xff, 0x00), containsString("unsupported value type 0xff"));
    }

    @Test
    public void shouldRejectAnOverlongValueTypeInAFieldType() {
        assertThat(sectionRejection(1, 1L, 0x5e, 0xff, 0x00, 0x00), containsString("GC struct and array types are not supported"));
    }

    @Test
    public void shouldRejectAnElementKindOtherThanASingleZeroByte() {
        // a passive segment (kind 1) whose element kind is the overlong 0x80 0x00
        assertThat(sectionRejection(9, 1L, 1L, 0x80, 0x00, 0L), containsString("unsupported element kind"));
        assertThat(sectionRejection(9, 1L, 3L, 0x01, 0L), containsString("unsupported element kind"));
    }

    @Test
    public void shouldRejectAnOverlongValueTypeInCodeLocals() {
        byte[] body = bytes(1L, 1L, 0xff, 0x00, 0x0b);
        assertThat(sectionRejection(10, 1L, (long) body.length, body), containsString("unsupported value type 0xff"));
    }

    @Test
    public void shouldRejectGcStructAndArrayTypes() {
        assertThat(rejection(WasmTestModules.gcStructModule(), 256), is("GC struct and array types are not supported"));
        assertThat(sectionRejection(1, 1L, 0x5e, 0x7f, 0x00), containsString("GC struct and array types are not supported"));
        assertThat(sectionRejection(1, 1L, 0x4e, 1L, 0x50, 0L, 0x5f, 0L), containsString("GC struct and array types are not supported"));
    }

    @Test
    public void shouldRejectNameMapsThatAreNotInIncreasingIndexOrder() {
        byte[] functionNames = bytes(2L, 1L, 1L, new byte[]{'a'}, 0L, 1L, new byte[]{'b'});
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 1, (long) functionNames.length, functionNames), containsString("increasing order"));
        byte[] repeated = bytes(2L, 1L, 1L, new byte[]{'a'}, 1L, 1L, new byte[]{'b'});
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 1, (long) repeated.length, repeated), containsString("increasing order"));
        byte[] localNames = bytes(2L, 1L, 0L, 0L, 0L);
        assertThat(sectionRejection(0, 4L, new byte[]{'n', 'a', 'm', 'e'}, 2, (long) localNames.length, localNames), containsString("increasing order"));
    }

    // --- function type arity and body size ---

    private static byte[] valueTypes(int count) {
        byte[] types = new byte[count];
        java.util.Arrays.fill(types, (byte) 0x7f);
        return types;
    }

    private static byte[] nopBody(int bodyBytes) {
        // locals (1) + nops + i32.const 1 (2) + end (1)
        byte[] nops = new byte[bodyBytes - 4];
        java.util.Arrays.fill(nops, (byte) 0x01);
        return concat(nops, i32Const(1), new byte[]{0x0b});
    }

    @Test
    public void shouldRejectAFunctionTypeWithTooManyParametersOrResults() {
        int over = WasmModuleInspector.MAX_FUNCTION_TYPE_ARITY + 1;
        assertThat(sectionRejection(1, 1L, 0x60, (long) over, valueTypes(over), 0L), containsString("parameters in one function type"));
        assertThat(sectionRejection(1, 1L, 0x60, 0L, (long) over, valueTypes(over)), containsString("results in one function type"));
    }

    @Test
    public void shouldRejectAFunctionBodyOverTheSizeLimit() {
        byte[] module = matchModule(noLocals(), nopBody(WasmModuleInspector.MAX_FUNCTION_BODY_BYTES + 1));

        assertThat(rejection(module, 256), containsString("bytes in one function body"));
        assertThat(rejection(module, 256), containsString("can be raised with -Xmx"));
    }

    // --- type forms beyond plain function types ---

    @Test
    public void shouldRejectDeclaredSupertypes() {
        assertThat(sectionRejection(1, 2L, 0x60, 0L, 0L, 0x50, 1L, 0L, 0x60, 0L, 0L), containsString("declared supertypes are not supported"));
        assertThat(sectionRejection(1, 2L, 0x60, 0L, 0L, 0x4f, 1L, 0L, 0x60, 0L, 0L), containsString("declared supertypes are not supported"));
    }

    @Test
    public void shouldRejectARecursiveGroupOfMoreThanOneType() {
        assertThat(sectionRejection(1, 1L, 0x4e, 2L, 0x60, 0L, 0L, 0x60, 0L, 0L), containsString("recursive type groups of more than one type are not supported"));
    }

    @Test
    public void shouldAcceptSingleTypeGroupsAndSubtypesWithoutSupertypes() {
        byte[] module = concat(HEADER, section(1, bytes(3L, 0x4e, 1L, 0x60, 0L, 0L, 0x50, 0L, 0x60, 0L, 0L, 0x4f, 0L, 0x60, 0L, 0L)));

        WasmModuleInspector.inspect(module, 1);
        Parser.parse(module);
    }

    @Test
    public void shouldRejectReferencesToADeclaredType() {
        assertThat(sectionRejection(1, 2L, 0x60, 0L, 0L, 0x60, 1L, 0x63, 0x00, 0L), containsString("references to a declared type are not supported"));
        assertThat(sectionRejection(1, 2L, 0x60, 0L, 0L, 0x60, 0L, 1L, 0x64, 0x00), containsString("references to a declared type are not supported"));
        byte[] body = bytes(1L, 1L, 0x63, 0x00, 0x0b);
        assertThat(sectionRejection(10, 1L, (long) body.length, body), containsString("references to a declared type are not supported"));
    }

    @Test
    public void shouldAcceptReferencesToAnAbstractType() {
        // (ref null func) and (ref extern), written with the abstract heap type codes
        byte[] module = concat(HEADER, section(1, bytes(1L, 0x60, 2L, 0x63, 0x70, 0x64, 0x6f, 0L)));

        WasmModuleInspector.inspect(module, 1);
        Parser.parse(module);
    }

    @Test
    public void shouldAcceptAFunctionTypeAndBodyAtTheLimits() {
        int arity = WasmModuleInspector.MAX_FUNCTION_TYPE_ARITY;
        WasmModuleInspector.inspect(concat(HEADER, section(1, bytes(1L, 0x60, (long) arity, valueTypes(arity), (long) arity, valueTypes(arity)))), 1);
        byte[] module = matchModule(noLocals(), nopBody(WasmModuleInspector.MAX_FUNCTION_BODY_BYTES));

        WasmModuleInspector.inspect(module, 1);
        Parser.parse(module);
    }

    // --- name section order ---

    private static byte[] nameSection(Object... subsections) {
        return concat(HEADER, section(0, bytes(concat(bytes(4L), new byte[]{'n', 'a', 'm', 'e'}), bytes(subsections))));
    }

    @Test
    public void shouldRejectRepeatedOrOutOfOrderNameSubsections() {
        byte[] names = bytes(1L, 0L, 1L, new byte[]{'a'});
        assertThat(rejection(nameSection(1, (long) names.length, names, 1, (long) names.length, names), 256), containsString("repeated or out of order"));
        byte[] locals = bytes(0L);
        assertThat(rejection(nameSection(2, (long) locals.length, locals, 1, (long) names.length, names), 256), containsString("repeated or out of order"));
        WasmModuleInspector.inspect(nameSection(1, (long) names.length, names, 2, (long) locals.length, locals), 256);
    }

    @Test
    public void shouldRejectANameIndexOutOfIntRange() {
        byte[] names = bytes(2L, 0L, 1L, new byte[]{'a'}, 0x8000_0000L, 1L, new byte[]{'b'});

        assertThat(rejection(nameSection(1, (long) names.length, names), 256), containsString("out of range"));
    }

    // --- custom sections ---

    @Test
    public void shouldAcceptCustomSectionsUpToTheLimit() {
        byte[] module = WasmTestModules.customSectionsModule(WasmModuleInspector.MAX_CUSTOM_SECTIONS);

        WasmModuleInspector.inspect(module, 1);
        Parser.parse(module);
    }

    @Test
    public void shouldRejectMoreCustomSectionsThanTheLimit() {
        byte[] module = WasmTestModules.customSectionsModule(WasmModuleInspector.MAX_CUSTOM_SECTIONS + 1);

        assertThat(rejection(module, 256), containsString("more than " + WasmModuleInspector.MAX_CUSTOM_SECTIONS + " custom sections"));
    }

    // --- instruction walk ---

    private static final byte[] FIVE_LOCALS = {0x01, 0x05, 0x7f};

    private static int bodiesAtTheSizeLimit() {
        return (WasmStore.MAX_MODULE_BYTES - 1024) / (WasmModuleInspector.MAX_FUNCTION_BODY_BYTES + 4);
    }

    @Test
    public void shouldNotCountOperandsThatLookLikeBlockOpcodes() {
        // i32.const 2..4; drop and local.get 2..4; drop
        byte[][] units = {{0x41, 0x02, 0x1a}, {0x41, 0x03, 0x1a}, {0x41, 0x04, 0x1a}, {0x20, 0x02, 0x1a}, {0x20, 0x03, 0x1a}, {0x20, 0x04, 0x1a}};
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        for (byte[] unit : units) {
            byte[] module = WasmTestModules.repeatedUnitModule(FIVE_LOCALS, unit, bodyBytes, bodiesAtTheSizeLimit());

            assertThat(WasmModuleInspector.inspect(module, 256).controlFlowWork, is(0L));
            Parser.parse(WasmTestModules.repeatedUnitModule(FIVE_LOCALS, unit, bodyBytes, 1));
        }
    }

    @Test
    public void shouldNotCountBranchTableLabelsAsBlocks() {
        // four nested blocks around i32.const 0 and a br_table whose labels are all 3
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        int labels = bodyBytes - 32;
        ByteArrayOutputStream unit = new ByteArrayOutputStream();
        unit.writeBytes(new byte[]{0x02, 0x40, 0x02, 0x40, 0x02, 0x40, 0x02, 0x40, 0x41, 0x00, 0x0e});
        unsigned(unit, labels);
        for (int i = 0; i <= labels; i++) {
            unit.write(0x03);
        }
        unit.writeBytes(new byte[]{0x0b, 0x0b, 0x0b, 0x0b});
        byte[] module = WasmTestModules.repeatedUnitModule(unit.toByteArray(), bodyBytes, bodiesAtTheSizeLimit());

        long bodyLength = unit.size() + 2;
        assertThat(WasmModuleInspector.inspect(module, 256).controlFlowWork, is(bodiesAtTheSizeLimit() * (bodyLength * 4 / 27)));
        Parser.parse(WasmTestModules.repeatedUnitModule(unit.toByteArray(), bodyBytes, 1));
    }

    @Test
    public void shouldCountTheSameControlFlowAsTheParserForEveryInstruction() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x00);
        // five enclosing blocks, so the branch labels below (up to 4) are in range
        for (int i = 0; i < 5; i++) {
            body.writeBytes(new byte[]{0x02, 0x40});
        }
        for (OpCode op : OpCode.values()) {
            if (op == OpCode.END || op == OpCode.ELSE) {
                continue;
            }
            if (op.opcode() > 0xff) {
                body.write(op.opcode() >> 8);
                unsigned(body, op.opcode() & 0xff);
            } else {
                body.write(op.opcode());
            }
            for (WasmEncoding immediate : OpCode.signature(op)) {
                body.writeBytes(immediateWithBlockOpcodeBytes(immediate));
            }
            if (op == OpCode.IF) {
                body.write(0x05);
            }
            if (op == OpCode.BLOCK || op == OpCode.LOOP || op == OpCode.IF || op == OpCode.TRY_TABLE) {
                body.write(0x0b);
            }
        }
        body.writeBytes(new byte[]{0x0b, 0x0b, 0x0b, 0x0b, 0x0b, 0x0b});
        byte[] module = singleBodyModule(body.toByteArray());

        WasmModule parsed = parseWithoutValidating(module);
        long weighted = 0;
        long instructions = 0;
        for (AnnotatedInstruction instruction : parsed.codeSection().getFunctionBody(0).instructions()) {
            instructions++;
            switch (instruction.opcode()) {
                case LOOP:
                case TRY_TABLE:
                    weighted += 9;
                    break;
                case IF:
                    weighted += 3;
                    break;
                case BLOCK:
                    weighted++;
                    break;
                default:
                    break;
            }
        }
        assertThat("every opcode was parsed", instructions > OpCode.values().length, is(true));
        assertThat(WasmModuleInspector.inspect(module, 256).controlFlowWork, is(body.size() * weighted / 27));
    }

    private static WasmModule parseWithoutValidating(byte[] module) {
        return Parser.builder().withValidation(false).build().parse(() -> new ByteArrayInputStream(module));
    }

    /** an encoding of each immediate kind full of bytes that are also block, loop and if opcodes */
    private static byte[] immediateWithBlockOpcodeBytes(WasmEncoding immediate) {
        switch (immediate) {
            case BYTE:
            case VARUINT:
            case VARSINT32:
                return new byte[]{0x03};
            case VARSINT64:
                return new byte[]{0x04};
            case FLOAT32:
                return new byte[]{0x02, 0x03, 0x04, 0x02};
            case FLOAT64:
                return new byte[]{0x03, 0x03, 0x03, 0x03, 0x04, 0x04, 0x04, 0x04};
            case V128:
                return new byte[]{0x04, 0x04, 0x04, 0x04, 0x03, 0x03, 0x03, 0x03, 0x02, 0x02, 0x02, 0x02, 0x03, 0x03, 0x03, 0x03};
            case VEC_VARUINT:
                return new byte[]{0x02, 0x03, 0x04};
            case VEC_CATCH:
                return new byte[]{0x02, 0x00, 0x03, 0x04, 0x02, 0x03};
            case BLOCK_TYPE:
                return new byte[]{0x63, 0x70};
            case VEC_VALUE_TYPE:
                return new byte[]{0x02, 0x7f, 0x64, 0x6f};
            case MEMARG:
                return new byte[]{0x40, 0x00, 0x03};
            default:
                throw new IllegalArgumentException(immediate.toString());
        }
    }

    @Test
    public void shouldRejectAnInstructionItCannotDecode() {
        byte[] unknown = singleBodyModule(new byte[]{0x00, (byte) 0xff, 0x0b});
        byte[] unknownPrefixed = singleBodyModule(new byte[]{0x00, (byte) 0xfc, 0x7f, 0x0b});
        byte[] outOfTable = singleBodyModule(new byte[]{0x00, (byte) 0xfc, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f, 0x0b});

        for (byte[] module : new byte[][]{unknown, unknownPrefixed, outOfTable}) {
            assertThat(rejection(module, 256), containsString("unsupported instruction"));
            assertThrows(RuntimeException.class, () -> parseWithoutValidating(module));
        }
    }

    @Test
    public void shouldRejectAnInstructionThatRunsPastItsBody() {
        assertThat(rejection(singleBodyModule(new byte[]{0x00, 0x41}), 256), containsString("unexpected end"));
        assertThat(rejection(singleBodyModule(new byte[]{0x00, 0x0e, 0x7f, 0x00, 0x0b}), 256), containsString("branch labels"));
    }

    @Test
    public void shouldRejectABodyClosedBeforeItsLastByte() {
        // an end that closes the function, then a loop
        byte[] body = {0x00, 0x0b, 0x03, 0x40, 0x0b};

        assertThat(rejection(singleBodyModule(body), 256), containsString("function body ends before its last byte"));
    }

    @Test
    public void shouldRejectABodyThatDoesNotCloseTheFunction() {
        // a block and its end, but no end for the function
        byte[] body = {0x00, 0x02, 0x40, 0x0b};

        assertThat(rejection(singleBodyModule(body), 256), containsString("does not end with the end of the function"));
    }

    @Test
    public void shouldWalkAModuleAtTheSizeLimitInLinearTime() {
        byte[] module = WasmTestModules.repeatedUnitModule(FIVE_LOCALS, new byte[]{0x41, 0x03, 0x1a}, WasmModuleInspector.MAX_FUNCTION_BODY_BYTES, bodiesAtTheSizeLimit());
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            WasmModuleInspector.inspect(module, 256);
            best = Math.min(best, System.nanoTime() - start);
        }

        assertThat("best of 5 walks took " + best / 1_000_000 + " ms", best < 500_000_000L, is(true));
    }

    // --- branch work ---

    @Test
    public void shouldCountHowManyBlocksEachBranchLeaves() {
        byte[] body = {
            0x00,
            0x02, 0x40, 0x02, 0x40,                   // two blocks
            0x0c, 0x01,                               // br 1: 1
            0x0c, 0x05,                               // br 5, past the function: 2
            0x0d, 0x00,                               // br_if 0: 0
            0x0e, 0x03, 0x00, 0x01, 0x09, 0x01,       // br_table 0 1 9, default 1: 0 + 1 + 2 + 1
            (byte) 0xd5, 0x01,                        // br_on_null 1: 1
            0x0b,                                     // end: one block left
            0x1f, 0x40, 0x02, 0x02, 0x00, 0x03, 0x03, // try_table, catch_all 0: 0, catch_all_ref 3: 1
            0x0b, 0x0b,                               // end, end: no blocks left
            0x0c, 0x03,                               // br 3: 0
            0x1a, 0x1a, 0x1b,                         // drop, drop, select
            0x0b
        };
        WasmModuleInspector.Footprint footprint = WasmModuleInspector.inspect(singleBodyModule(body), 256);

        assertThat(footprint.branchHops, is(9L));
        assertThat(footprint.dropsAndSelects, is(3L));
    }

    @Test
    public void shouldRejectBranchesOutOfDeeplyNestedBlocks() {
        int bodyBytes = WasmModuleInspector.MAX_FUNCTION_BODY_BYTES;
        int depth = bodyBytes / 16;
        byte[] body = WasmTestModules.deepBranchTableBody(depth, bodyBytes);
        long hopsPerBody = WasmModuleInspector.inspect(WasmTestModules.sameBodiesModule(body, 1), 256).branchHops;
        int bodies = (int) (WasmModuleInspector.MAX_BRANCH_HOPS / hopsPerBody) + 1;
        byte[] module = WasmTestModules.sameBodiesModule(body, bodies);

        assertThat("within the block bound", (long) bodies * (body.length * (long) depth / 27) <= WasmModuleInspector.MAX_CONTROL_FLOW_WORK, is(true));
        assertThat(rejection(module, 256), containsString("too complex to check"));
        WasmModuleInspector.inspect(WasmTestModules.sameBodiesModule(body, bodies - 1), 256);
    }

    @Test
    public void shouldAcceptACompiledSwitch() {
        // a switch of 300 cases: 300 nested blocks, a br_table to each, and code after each block
        int cases = 300;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(FIVE_LOCALS);
        for (int i = 0; i < cases; i++) {
            body.writeBytes(new byte[]{0x02, 0x40});
        }
        body.writeBytes(new byte[]{0x20, 0x00, 0x0e});
        unsigned(body, cases - 1);
        for (int i = 0; i < cases; i++) {
            unsigned(body, i);
        }
        for (int i = 0; i < cases; i++) {
            body.writeBytes(new byte[]{0x0b, 0x41, 0x03, 0x21, 0x01});
        }
        body.write(0x0b);
        byte[] module = WasmTestModules.sameBodiesModule(body.toByteArray(), 1);

        assertThat(WasmModuleInspector.inspect(module, 256).branchHops, is((long) cases * (cases - 1) / 2));
        Parser.parse(module);
    }
}
