package org.mockserver.wasm;

import com.dylibso.chicory.wasm.types.OpCode;
import com.dylibso.chicory.wasm.types.WasmEncoding;

import java.util.Arrays;
import java.util.List;

/**
 * Structural pre-check of a WASM binary, run before it is parsed.
 * <p>
 * Reads the type, import, table, memory, export, element, code, data and {@code name} sections in full; for
 * the function, global and tag sections it reads only the count. In the code section it decodes each
 * instruction and its immediates but does not check them. The start and data-count sections, other custom
 * sections' contents, and global types and initialisers are left to the parser. It rejects a module with more than
 * {@link #MAX_CUSTOM_SECTIONS} custom sections; where a count or byte length it reads is larger than the bytes
 * left in its section (or subsection); where a field it reads is encoded in a form the parser would read
 * differently; where names or name subsections are not in strictly increasing order; that declares GC struct
 * or array types, supertypes or recursive groups of more than one type; that refers to a declared type in a
 * function type, import, local, element segment or block type; whose function types or bodies are over
 * {@link #MAX_FUNCTION_TYPE_ARITY} or {@link #MAX_FUNCTION_BODY_BYTES}; with an instruction it cannot decode;
 * with a function body that is not closed by an {@code end} at its last byte, or closed before it;
 * whose bodies together exceed {@link #MAX_CONTROL_FLOW_WORK} or {@link #MAX_BRANCH_HOPS}; or whose declarations exceed limits
 * derived from {@code wasmMaxMemoryPages}. It allocates nothing in proportion to any count it reads. It is
 * not a validator.
 */
final class WasmModuleInspector {

    static final int MAX_TABLES = 16;
    /** the most custom sections, including {@code name}, one module may hold */
    static final int MAX_CUSTOM_SECTIONS = 64;
    /** the most parameters, and the most results, one function type may declare */
    static final int MAX_FUNCTION_TYPE_ARITY = 32;
    /**
     * The largest function body: 1/32768 of the maximum heap, between 8 KiB and 64 KiB (32 KiB for a 1 GiB
     * heap). Checking a body can need a few kilobytes of heap per byte of a malformed body.
     */
    static final int MAX_FUNCTION_BODY_BYTES = (int) Math.max(8L * 1024, Math.min(64L * 1024, Runtime.getRuntime().maxMemory() / 32768));
    /**
     * The most control-flow work the parser may be asked to do for one module: the sum over function bodies of
     * the body length times its count of block, loop and if instructions, weighted by how much each costs to parse.
     */
    static final long MAX_CONTROL_FLOW_WORK = 1L << 29;
    /**
     * The most branch work the parser may be asked to do for one module: the sum over every branch label
     * ({@code br}, {@code br_if}, {@code br_table}, {@code br_on_*} and {@code try_table} catches) of the
     * number of enclosing blocks it leaves.
     */
    static final long MAX_BRANCH_HOPS = 1L << 28;
    /** the parser's own per-group limit; also the ceiling of the per-function limit. */
    static final int CHICORY_MAX_FUNCTION_LOCALS = 50_000;

    private static final int SECTION_CUSTOM = 0;
    private static final int SECTION_TYPE = 1;
    private static final int SECTION_IMPORT = 2;
    private static final int SECTION_FUNCTION = 3;
    private static final int SECTION_TABLE = 4;
    private static final int SECTION_MEMORY = 5;
    private static final int SECTION_GLOBAL = 6;
    private static final int SECTION_ELEMENT = 9;
    private static final int SECTION_EXPORT = 7;
    private static final int SECTION_CODE = 10;
    private static final int SECTION_DATA = 11;
    private static final int SECTION_TAG = 13;
    private static final byte[] NAME_SECTION = {'n', 'a', 'm', 'e'};
    /** one past the largest opcode the parser's table holds, prefixed opcodes included */
    private static final int OP_CODES_SIZE = 0xFF00;

    private final byte[] bytes;
    private final Limits limits;
    private int position;
    /** reads may not pass this: the end of the current section or subsection */
    private int limit;

    private long totalLocals;
    private long controlFlowWork;
    private long branchHops;
    private long dropsAndSelects;
    private long dataBytes;
    private long customBytes;
    private int customSections;
    private long totalTableElements;
    private long totalElementEntries;

    private WasmModuleInspector(byte[] bytes, Limits limits) {
        this.bytes = bytes;
        this.limits = limits;
    }

    /**
     * The declaration limits for a given {@code wasmMaxMemoryPages}. Each is sized so the memory it can
     * pin is small relative to the linear-memory limit of {@code pages * 64 KiB}.
     */
    static final class Limits {
        final long maxFunctionLocals;
        final long maxModuleLocals;
        final long maxTableElements;
        final long maxElementEntries;
        final long maxGlobals;

        Limits(int maxMemoryPages) {
            long pages = Math.max(1, maxMemoryPages);
            this.maxFunctionLocals = Math.max(1024, Math.min(CHICORY_MAX_FUNCTION_LOCALS, pages * 16));
            this.maxModuleLocals = pages * 8192;
            this.maxTableElements = pages * 4096;
            this.maxElementEntries = pages * 4096;
            this.maxGlobals = pages * 1024;
        }
    }

    /**
     * Counts that drive the size of the parsed form, used to weigh a cache entry.
     */
    static final class Footprint {
        final long totalLocals;
        final long totalElementEntries;
        /** bytes held as raw data by the parsed form: data-segment payloads and non-{@code name} custom sections */
        final long rawBytes;
        /** the control-flow work estimate checked against {@link #MAX_CONTROL_FLOW_WORK} */
        final long controlFlowWork;
        /** the branch work checked against {@link #MAX_BRANCH_HOPS} */
        final long branchHops;
        /** {@code drop} and {@code select} instructions, each of which the parsed form gives its own array */
        final long dropsAndSelects;

        Footprint(long totalLocals, long totalElementEntries) {
            this(totalLocals, totalElementEntries, 0);
        }

        Footprint(long totalLocals, long totalElementEntries, long rawBytes) {
            this(totalLocals, totalElementEntries, rawBytes, 0);
        }

        Footprint(long totalLocals, long totalElementEntries, long rawBytes, long controlFlowWork) {
            this(totalLocals, totalElementEntries, rawBytes, controlFlowWork, 0, 0);
        }

        Footprint(long totalLocals, long totalElementEntries, long rawBytes, long controlFlowWork, long branchHops, long dropsAndSelects) {
            this.totalLocals = totalLocals;
            this.totalElementEntries = totalElementEntries;
            this.rawBytes = rawBytes;
            this.controlFlowWork = controlFlowWork;
            this.branchHops = branchHops;
            this.dropsAndSelects = dropsAndSelects;
        }
    }

    /**
     * Raised when a module's structure, or a declaration over a limit, is rejected before parsing. Its
     * message is safe to return to a client.
     */
    static final class RejectedException extends RuntimeException {
        RejectedException(String message) {
            super(message);
        }
    }

    static Footprint inspect(byte[] bytes, int maxMemoryPages) {
        if (bytes == null) {
            throw new RejectedException("WASM module is empty");
        }
        WasmModuleInspector inspector = new WasmModuleInspector(bytes, new Limits(maxMemoryPages));
        inspector.inspectModule();
        return new Footprint(inspector.totalLocals, inspector.totalElementEntries, inspector.dataBytes + inspector.customBytes,
            inspector.controlFlowWork, inspector.branchHops, inspector.dropsAndSelects);
    }

    private void inspectModule() {
        if (bytes.length < 8 || bytes[0] != 0x00 || bytes[1] != 0x61 || bytes[2] != 0x73 || bytes[3] != 0x6d) {
            throw new RejectedException("missing the WASM magic number");
        }
        position = 8;
        while (position < bytes.length) {
            limit = bytes.length;
            int id = readByte();
            long size = readU32();
            if (size > bytes.length - position) {
                throw new RejectedException("section " + id + " runs past the end of the module");
            }
            int end = position + (int) size;
            limit = end;
            switch (id) {
                case SECTION_CUSTOM:
                    requireAtMost(++customSections, MAX_CUSTOM_SECTIONS, "custom sections");
                    inspectCustom();
                    break;
                case SECTION_TYPE:
                    inspectTypes();
                    break;
                case SECTION_IMPORT:
                    inspectImports();
                    break;
                case SECTION_FUNCTION:
                case SECTION_TAG:
                    readCount("declarations");
                    break;
                case SECTION_TABLE:
                    inspectTables();
                    break;
                case SECTION_MEMORY:
                    if (readCount("memories") > 1) {
                        throw new RejectedException("module declares more than one memory");
                    }
                    break;
                case SECTION_GLOBAL:
                    requireAtMost(readCount("globals"), limits.maxGlobals, "globals");
                    break;
                case SECTION_EXPORT:
                    inspectExports();
                    break;
                case SECTION_ELEMENT:
                    inspectElements();
                    break;
                case SECTION_CODE:
                    inspectCode();
                    break;
                case SECTION_DATA:
                    inspectData();
                    break;
                default:
                    break;
            }
            position = end;
        }
    }

    private void inspectCustom() {
        long nameLength = readLength("section name");
        boolean nameSection = nameLength == NAME_SECTION.length
            && Arrays.equals(bytes, position, position + NAME_SECTION.length, NAME_SECTION, 0, NAME_SECTION.length);
        skip((int) nameLength);
        if (!nameSection) {
            customBytes += limit - position;
            return;
        }
        int sectionEnd = limit;
        int previousId = -1;
        while (position < sectionEnd) {
            limit = sectionEnd;
            int id = readByte();
            if (id <= previousId) {
                throw new RejectedException("name subsections are repeated or out of order");
            }
            previousId = id;
            int subsectionLength = (int) readLength("name subsection");
            int subsectionEnd = position + subsectionLength;
            limit = subsectionEnd;
            switch (id) {
                case 0:
                    readName();
                    break;
                case 2:
                case 3:
                    long groups = readCount("name groups");
                    long previousGroup = -1;
                    for (long i = 0; i < groups; i++) {
                        previousGroup = readIncreasingIndex(previousGroup);
                        skipNameMap();
                    }
                    break;
                case 1:
                case 5:
                case 6:
                case 7:
                case 8:
                case 9:
                case 11:
                    skipNameMap();
                    break;
                default:
                    break;
            }
            position = subsectionEnd;
        }
        limit = sectionEnd;
    }

    private void skipNameMap() {
        long names = readCount("names");
        long previous = -1;
        for (long i = 0; i < names; i++) {
            previous = readIncreasingIndex(previous);
            readName();
        }
    }

    private long readIncreasingIndex(long previous) {
        long index = readU32();
        if (index > Integer.MAX_VALUE) {
            throw new RejectedException("name section index " + index + " is out of range");
        }
        if (index <= previous) {
            throw new RejectedException("name section indices are not in increasing order");
        }
        return index;
    }

    private void inspectTypes() {
        long recursiveGroups = readCount("types");
        for (long i = 0; i < recursiveGroups; i++) {
            long form = readU32();
            if (form == 0x4e) {
                long subtypes = readCount("types in a recursive group");
                if (subtypes > 1) {
                    throw new RejectedException("recursive type groups of more than one type are not supported");
                }
                for (long t = 0; t < subtypes; t++) {
                    skipSubType(readU32());
                }
            } else {
                skipSubType(form);
            }
        }
    }

    private void skipSubType(long form) {
        if (form == 0x50 || form == 0x4f) {
            if (readCount("supertypes") > 0) {
                throw new RejectedException("declared supertypes are not supported");
            }
            form = readU32();
        }
        switch ((int) form) {
            case 0x5e:
            case 0x5f:
                throw new RejectedException("GC struct and array types are not supported");
            case 0x60:
                long parameters = readCount("function parameters");
                requireAtMost(parameters, MAX_FUNCTION_TYPE_ARITY, "parameters in one function type");
                for (long i = 0; i < parameters; i++) {
                    readValueType();
                }
                long results = readCount("function results");
                requireAtMost(results, MAX_FUNCTION_TYPE_ARITY, "results in one function type");
                for (long i = 0; i < results; i++) {
                    readValueType();
                }
                break;
            default:
                throw new RejectedException("unsupported type form 0x" + Long.toHexString(form));
        }
    }

    private void inspectImports() {
        long imports = readCount("imports");
        for (long i = 0; i < imports; i++) {
            readName();
            readName();
            long kind = readU32();
            switch ((int) kind) {
                case 0:
                    readU32();
                    break;
                case 1:
                    readValueType();
                    skipLimits();
                    break;
                case 2:
                    skipLimits();
                    break;
                case 3:
                    readValueType();
                    readByte();
                    break;
                case 4:
                    readByte();
                    readU32();
                    break;
                default:
                    throw new RejectedException("unsupported import kind " + kind);
            }
        }
    }

    private void skipLimits() {
        int flags = readByte();
        if (flags > 0x03) {
            throw new RejectedException("unsupported limits flag 0x" + Integer.toHexString(flags));
        }
        readU32();
        if ((flags & 0x01) != 0) {
            readU32();
        }
    }

    private void inspectExports() {
        long exports = readCount("exports");
        for (long i = 0; i < exports; i++) {
            readName();
            readU32();
            readU32();
        }
    }

    /**
     * Walks one body's instructions, from just after its local declarations to {@code end}, decoding each
     * opcode and its immediates as the parser does, and returns an over-estimate of the parser's control-flow
     * work: the body length times its count of block, if and loop instructions, weighted 1 : 3 : 9 by how much
     * each costs to parse ({@code try_table} is weighted as a loop). It also adds to {@link #branchHops}, for
     * each branch label, how many enclosing blocks the branch leaves, and counts {@code drop} and
     * {@code select} instructions. An instruction that cannot be decoded or that runs past the end of the
     * body, an {@code end} that closes the function before the body's last byte, and a body whose last
     * instruction does not close the function, are rejected.
     */
    private long controlFlowWork(int start, int end) {
        long loops = 0;
        long ifs = 0;
        long blocks = 0;
        long depth = 0;
        boolean closed = false;
        while (position < end) {
            int code = readByte();
            if (code >= 0xfb && code < 0xff) {
                code = (int) Math.min(OP_CODES_SIZE, ((long) code << 8) + readU32());
            }
            OpCode op = code < OP_CODES_SIZE ? OpCode.byOpCode(code) : null;
            if (op == null) {
                throw new RejectedException("unsupported instruction 0x" + Integer.toHexString(code) + " in a function body");
            }
            switch (op) {
                case BLOCK:
                    blocks++;
                    skipImmediate(WasmEncoding.BLOCK_TYPE);
                    depth++;
                    break;
                case LOOP:
                    loops++;
                    skipImmediate(WasmEncoding.BLOCK_TYPE);
                    depth++;
                    break;
                case IF:
                    ifs++;
                    skipImmediate(WasmEncoding.BLOCK_TYPE);
                    depth++;
                    break;
                case TRY_TABLE:
                    loops++;
                    skipImmediate(WasmEncoding.BLOCK_TYPE);
                    // catch labels are relative to the blocks around the try_table
                    for (long n = readCount("catch clauses"); n > 0; n--) {
                        int kind = readByte();
                        if (kind > 3) {
                            throw new RejectedException("unsupported catch clause 0x" + Integer.toHexString(kind));
                        }
                        if (kind < 2) {
                            readU32();
                        }
                        branch(depth);
                    }
                    depth++;
                    break;
                case END:
                    if (depth > 0) {
                        depth--;
                    } else if (position == end) {
                        closed = true;
                    } else {
                        throw new RejectedException("function body ends before its last byte");
                    }
                    break;
                case BR:
                case BR_IF:
                case BR_ON_NULL:
                case BR_ON_NON_NULL:
                    branch(depth);
                    break;
                case BR_TABLE:
                    // the labels, then the default label
                    for (long n = readCount("branch labels"); n >= 0; n--) {
                        branch(depth);
                    }
                    break;
                case BR_ON_CAST:
                case BR_ON_CAST_FAIL:
                    skip(1);
                    branch(depth);
                    readSigned32();
                    readSigned32();
                    break;
                case DROP:
                case SELECT:
                    // the parser gives each of these its own operand array
                    dropsAndSelects++;
                    break;
                default:
                    List<WasmEncoding> signature = OpCode.signature(op);
                    for (int i = 0; i < signature.size(); i++) {
                        skipImmediate(signature.get(i));
                    }
                    break;
            }
        }
        if (!closed) {
            throw new RejectedException("function body does not end with the end of the function");
        }
        return (end - start) * (9 * loops + 3 * ifs + blocks) / 27;
    }

    /** Reads a branch label and adds the number of enclosing blocks it leaves to {@link #branchHops}. */
    private void branch(long depth) {
        branchHops += Math.min(readU32(), depth);
    }

    private void skipImmediate(WasmEncoding immediate) {
        switch (immediate) {
            case BYTE:
                skip(1);
                break;
            case VARUINT:
                readU32();
                break;
            case VARSINT32:
                readSigned32();
                break;
            case VARSINT64:
                readSigned();
                break;
            case FLOAT32:
                skip(4);
                break;
            case FLOAT64:
                skip(8);
                break;
            case V128:
                skip(16);
                break;
            case VEC_VARUINT:
                for (long n = readCount("indices"); n > 0; n--) {
                    readU32();
                }
                break;
            case VEC_VALUE_TYPE:
                for (long n = readCount("value types"); n > 0; n--) {
                    readValueType();
                }
                break;
            case BLOCK_TYPE:
                long blockType = readU32();
                if ((blockType == 0x63 || blockType == 0x64) && readSigned32() >= 0) {
                    throw new RejectedException("references to a declared type are not supported");
                }
                break;
            case MEMARG:
                if ((readU32() >> 6) != 0) {
                    readU32();
                }
                readU32();
                break;
            default:
                throw new RejectedException("unsupported instruction immediate " + immediate);
        }
    }

    private void inspectData() {
        long segments = readCount("data segments");
        for (long i = 0; i < segments; i++) {
            long mode = readU32();
            if (mode == 2) {
                readU32();
            }
            if (mode == 0 || mode == 2) {
                skipConstantExpression();
            } else if (mode != 1) {
                throw new RejectedException("unsupported data segment kind " + mode);
            }
            int length = (int) readLength("data segment bytes");
            dataBytes += length;
            skip(length);
        }
    }

    private void readName() {
        skip((int) readLength("name"));
    }

    private void inspectTables() {
        long count = readCount("tables");
        requireAtMost(count, MAX_TABLES, "tables");
        for (long i = 0; i < count; i++) {
            int referenceType = readByte();
            if (referenceType != 0x70 && referenceType != 0x6f) {
                throw new RejectedException("unsupported table type 0x" + Integer.toHexString(referenceType));
            }
            int flags = readByte();
            if (flags != 0x00 && flags != 0x01) {
                throw new RejectedException("unsupported table limits flag 0x" + Integer.toHexString(flags));
            }
            totalTableElements += readU32();
            if (flags == 0x01) {
                readU32();
            }
            requireAtMost(totalTableElements, limits.maxTableElements, "initial table elements");
        }
    }

    private void inspectElements() {
        long segments = readCount("element segments");
        for (long i = 0; i < segments; i++) {
            long flags = readU32();
            boolean expressions;
            switch ((int) flags) {
                case 0:
                    skipConstantExpression();
                    expressions = false;
                    break;
                case 1:
                case 3:
                    readElementKind();
                    expressions = false;
                    break;
                case 2:
                    readU32();
                    skipConstantExpression();
                    readElementKind();
                    expressions = false;
                    break;
                case 4:
                    skipConstantExpression();
                    expressions = true;
                    break;
                case 5:
                case 7:
                    readValueType();
                    expressions = true;
                    break;
                case 6:
                    readU32();
                    skipConstantExpression();
                    readValueType();
                    expressions = true;
                    break;
                default:
                    throw new RejectedException("unsupported element segment kind " + flags);
            }
            long entries = readCount("element segment entries");
            totalElementEntries += entries;
            requireAtMost(totalElementEntries, limits.maxElementEntries, "element segment entries");
            for (long e = 0; e < entries; e++) {
                if (expressions) {
                    skipConstantExpression();
                } else {
                    readU32();
                }
            }
        }
    }

    private void inspectCode() {
        int sectionEnd = limit;
        long bodies = readCount("function bodies");
        for (long i = 0; i < bodies; i++) {
            limit = sectionEnd;
            int bodyLength = (int) readLength("function body");
            if (bodyLength > MAX_FUNCTION_BODY_BYTES) {
                throw new RejectedException("module declares more than " + MAX_FUNCTION_BODY_BYTES + " bytes in one function body"
                    + " (the limit is 1/32768 of the maximum heap, so it can be raised with -Xmx, up to 64 KiB)");
            }
            int bodyEnd = position + bodyLength;
            limit = bodyEnd;
            long groups = readCount("local groups");
            long functionLocals = 0;
            for (long g = 0; g < groups; g++) {
                functionLocals += readU32();
                requireAtMost(functionLocals, limits.maxFunctionLocals, "locals in one function");
                readValueType();
            }
            totalLocals += functionLocals;
            requireAtMost(totalLocals, limits.maxModuleLocals, "locals in the module");
            controlFlowWork += controlFlowWork(bodyEnd - bodyLength, bodyEnd);
            if (controlFlowWork > MAX_CONTROL_FLOW_WORK || branchHops > MAX_BRANCH_HOPS) {
                throw new RejectedException("module's function bodies are too complex to check (too many nested or sibling blocks, or branches out of them)");
            }
            position = bodyEnd;
        }
        limit = sectionEnd;
    }

    private void readElementKind() {
        if (readByte() != 0x00) {
            throw new RejectedException("unsupported element kind");
        }
    }

    /** A vector count: each item takes at least one byte, so a count over the bytes left is malformed. */
    private long readCount(String what) {
        long count = readU32();
        if (count > limit - position) {
            throw new RejectedException("module declares " + count + " " + what + " in " + (limit - position) + " bytes");
        }
        return count;
    }

    /** A byte length, which must fit in the bytes left in the current section or subsection. */
    private long readLength(String what) {
        long length = readU32();
        if (length > limit - position) {
            throw new RejectedException(what + " of " + length + " bytes runs past its section");
        }
        return length;
    }

    private void skipConstantExpression() {
        while (true) {
            int opcode = readByte();
            switch (opcode) {
                case 0x0b:
                    return;
                case 0x41:
                case 0xd0:
                    readSigned32();
                    break;
                case 0x42:
                    readSigned();
                    break;
                case 0x43:
                    skip(4);
                    break;
                case 0x44:
                    skip(8);
                    break;
                case 0x23:
                case 0xd2:
                    readU32();
                    break;
                case 0x6a:
                case 0x6b:
                case 0x6c:
                case 0x7c:
                case 0x7d:
                case 0x7e:
                    break;
                case 0xfd:
                    if (readU32() != 12) {
                        throw new RejectedException("unsupported instruction in a constant expression");
                    }
                    skip(16);
                    break;
                default:
                    throw new RejectedException("unsupported instruction 0x" + Integer.toHexString(opcode) + " in a constant expression");
            }
        }
    }

    /**
     * A value type, which must be a single-byte known type code; a reference type with an explicit heap
     * type ({@code 0x63}/{@code 0x64}) is followed by a signed 32-bit heap type.
     */
    private void readValueType() {
        int type = readByte();
        switch (type) {
            case 0x7f: // i32
            case 0x7e: // i64
            case 0x7d: // f32
            case 0x7c: // f64
            case 0x7b: // v128
            case 0x70: // funcref
            case 0x6f: // externref
            case 0x69: // exnref
            case 0x6e: // anyref
            case 0x6d: // eqref
            case 0x6c: // i31ref
            case 0x6b: // structref
            case 0x6a: // arrayref
            case 0x71: // nullref
            case 0x72: // nullexternref
            case 0x73: // nullfuncref
                return;
            case 0x63:
            case 0x64:
                if (readSigned32() >= 0) {
                    throw new RejectedException("references to a declared type are not supported");
                }
                return;
            default:
                throw new RejectedException("unsupported value type 0x" + Integer.toHexString(type));
        }
    }

    private static void requireAtMost(long value, long limit, String what) {
        if (value > limit) {
            throw new RejectedException("module declares more than " + limit + " " + what);
        }
    }

    private int readByte() {
        if (position >= limit) {
            throw new RejectedException("unexpected end of the module");
        }
        return bytes[position++] & 0xff;
    }

    private void skip(int count) {
        if (count < 0 || count > limit - position) {
            throw new RejectedException("unexpected end of the module");
        }
        position += count;
    }

    private long readU32() {
        long result = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = readByte();
            result |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                if (result > 0xFFFFFFFFL) {
                    throw new RejectedException("integer out of range");
                }
                return result;
            }
        }
        throw new RejectedException("integer representation too long");
    }

    private long readSigned32() {
        long result = 0;
        int shift = 0;
        for (int i = 0; i < 5; i++) {
            int next = readByte();
            result |= (long) (next & 0x7f) << shift;
            shift += 7;
            if ((next & 0x80) == 0) {
                return (next & 0x40) != 0 ? result | (-1L << shift) : result;
            }
        }
        throw new RejectedException("integer representation too long");
    }

    private void readSigned() {
        for (int i = 0; i < 10; i++) {
            if ((readByte() & 0x80) == 0) {
                return;
            }
        }
        throw new RejectedException("integer representation too long");
    }
}
