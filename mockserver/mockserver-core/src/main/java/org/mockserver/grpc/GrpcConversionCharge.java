package org.mockserver.grpc;

import com.google.protobuf.Descriptors;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * The running estimate of what one conversion has decoded, against the memory limit of its
 * {@link GrpcConversionBudget}, and, from protobuf, a lower bound on the length of the JSON it will print.
 */
final class GrpcConversionCharge {

    private final long limit;
    private final long jsonLimit;
    private final String limitSource;
    private final long shownJsonLimit;
    private final String jsonLimitSource;
    private long total;
    private long jsonFloor;
    // the largest copy the printer or reader makes of one value, which it holds only while it handles that value
    private long printerCopy;
    private boolean wideStrings;
    private Map<Descriptors.EnumDescriptor, IntSet> unknownEnumValues;

    GrpcConversionCharge(long limit, long jsonLimit) {
        this(limit, jsonLimit, GrpcConversionBudget.MEMORY_FACTOR_PROPERTY, jsonLimit, GrpcConversionBudget.JSON_FACTOR_PROPERTY);
    }

    /**
     * @param jsonLimit       the most JSON this message may print
     * @param shownJsonLimit  the limit a refusal reports: {@code jsonLimit}, or the limit of the body whose
     *                        room it is
     * @param jsonLimitSource what set the reported limit
     */
    GrpcConversionCharge(GrpcConversionBudget budget, long jsonLimit, long shownJsonLimit, String jsonLimitSource) {
        this(budget.memoryLimit(), jsonLimit, budget.memoryLimitSource(), shownJsonLimit, jsonLimitSource);
    }

    private GrpcConversionCharge(long limit, long jsonLimit, String limitSource, long shownJsonLimit, String jsonLimitSource) {
        this.limit = limit;
        this.jsonLimit = jsonLimit;
        this.limitSource = limitSource;
        this.shownJsonLimit = shownJsonLimit;
        this.jsonLimitSource = jsonLimitSource;
    }

    void add(long amount) {
        total += amount;
        if (total > limit) {
            throw GrpcConversionLimitException.exceeded("decoded size of gRPC message", limit, "bytes", limitSource);
        }
    }

    /**
     * Charges a number an open enum declares no value for, once for each distinct number, which is what
     * protobuf keeps a value descriptor for.
     */
    void addUnknownEnumValue(Descriptors.EnumDescriptor type, int number) {
        if (unknownEnumValues == null) {
            unknownEnumValues = new HashMap<>();
        }
        if (unknownEnumValues.computeIfAbsent(type, t -> new IntSet()).add(number)) {
            add(GrpcConversionCostModel.unknownEnumValue(type));
        }
    }

    /**
     * Counts characters the printed JSON is certain to contain.
     */
    void addJson(long characters) {
        jsonFloor += characters;
        if (jsonFloor > jsonLimit) {
            throw GrpcConversionLimitException.exceeded("JSON of gRPC message", shownJsonLimit, "characters", jsonLimitSource);
        }
    }

    /**
     * Charges the copy the printer makes of a string it escapes with Gson, a type URL or the paths of a
     * field mask, of {@code characters} once escaped, one byte for each character, or two if {@code wide}:
     * the writer it escapes into, with its spare capacity, and the string made from it. Only the largest
     * copy, printed or read, is charged, as each is released before the next is made.
     */
    void addPrintedString(long characters, boolean wide) {
        wideStrings |= wide;
        addStringCopy(characters, wide);
    }

    /**
     * Charges the copy the JSON reader makes of a string or name it reads: the builder it reads it into,
     * with its spare capacity, and the string made from it.
     */
    void addReadString(String text) {
        long length = text.length();
        if (GrpcConversionBudget.heapTaken(2 * (2 * length + 2)) + GrpcConversionBudget.heapTaken(2 * length) <= printerCopy) {
            return;
        }
        boolean wide = false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0xFF) {
                wide = true;
                break;
            }
        }
        addStringCopy(length, wide);
    }

    private void addStringCopy(long characters, boolean wide) {
        long width = wide ? 2 : 1;
        addPrinterCopy(GrpcConversionBudget.heapTaken(width * (2 * characters + 2)) + GrpcConversionBudget.heapTaken(width * characters));
    }

    /**
     * Notes whether a string decoded holds a character above one byte, so the JSON printed from it may hold
     * two bytes for each character.
     */
    void noteWideString(boolean wide) {
        wideStrings |= wide;
    }

    /**
     * Charges the copy the printer makes while it encodes {@code bytes} as base64: the bytes, and the
     * builder and string of their encoding.
     */
    void addPrintedBytes(long bytes) {
        long encoded = 4 * ((bytes + 2) / 3);
        addPrinterCopy(GrpcConversionBudget.heapTaken(bytes) + 2 * GrpcConversionBudget.heapTaken(encoded));
    }

    private void addPrinterCopy(long bytes) {
        if (bytes > printerCopy) {
            long more = bytes - printerCopy;
            printerCopy = bytes;
            add(more);
        }
    }

    /**
     * Whether any string charged holds a character above one byte, so its JSON may hold two bytes for each
     * character.
     */
    boolean wideStrings() {
        return wideStrings;
    }

    /**
     * A charge with the same limits and nothing charged.
     */
    GrpcConversionCharge emptyCopy() {
        return new GrpcConversionCharge(limit, jsonLimit, limitSource, shownJsonLimit, jsonLimitSource);
    }

    long total() {
        return total;
    }

    long jsonFloor() {
        return jsonFloor;
    }

    /**
     * A set of ints in an open-addressed table, a few bytes for each, as it holds at most one number for
     * each {@link GrpcConversionCostModel#UNKNOWN_ENUM_VALUE} bytes of the limit.
     */
    private static final class IntSet {
        private static final int EMPTY = Integer.MIN_VALUE;
        private int[] table = new int[16];
        private int size;
        private boolean hasEmpty;

        {
            Arrays.fill(table, EMPTY);
        }

        boolean add(int value) {
            if (value == EMPTY) {
                boolean added = !hasEmpty;
                hasEmpty = true;
                return added;
            }
            int mask = table.length - 1;
            int slot = mix(value) & mask;
            while (table[slot] != EMPTY) {
                if (table[slot] == value) {
                    return false;
                }
                slot = (slot + 1) & mask;
            }
            table[slot] = value;
            if (++size * 2 > table.length) {
                grow();
            }
            return true;
        }

        private void grow() {
            int[] old = table;
            table = new int[old.length * 2];
            Arrays.fill(table, EMPTY);
            int mask = table.length - 1;
            for (int value : old) {
                if (value != EMPTY) {
                    int slot = mix(value) & mask;
                    while (table[slot] != EMPTY) {
                        slot = (slot + 1) & mask;
                    }
                    table[slot] = value;
                }
            }
        }

        private static int mix(int value) {
            int h = value * 0x9E3779B9;
            return h ^ (h >>> 16);
        }
    }

    static void checkDepth(int depth) {
        if (depth > GrpcConversionBudget.MAX_NESTING_DEPTH) {
            throw new GrpcConversionLimitException("gRPC message nesting exceeded maximum depth of " + GrpcConversionBudget.MAX_NESTING_DEPTH);
        }
    }
}
