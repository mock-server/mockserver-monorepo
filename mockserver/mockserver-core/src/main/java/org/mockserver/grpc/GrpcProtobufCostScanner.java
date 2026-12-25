package org.mockserver.grpc;

import com.google.protobuf.Descriptors;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.TypeRegistry;

import java.util.BitSet;

import static org.mockserver.grpc.GrpcConversionCostModel.*;

/**
 * Walks the protobuf wire bytes of one message, without decoding them, and charges what decoding them would
 * allocate to a {@link GrpcConversionCharge}, with the indentation the printer is certain to write for each
 * message it prints as an object.
 * <p>
 * {@link #scanFollowingAny} also charges the content of each {@code google.protobuf.Any}, which the printer
 * decodes again. That holds only while no singular field on the way to an {@code Any} appears twice in one
 * message, as decoding merges the two, and while each {@code Any} has the standard shape; it reports any other
 * message, and {@link #scan} then charges the message without the content, which is charged once the message
 * is decoded.
 * <p>
 * Bytes protobuf itself would reject end the walk quietly, so the parse that follows reports the same
 * error it always did.
 */
final class GrpcProtobufCostScanner {

    private static final int VARINT = 0;
    private static final int FIXED64 = 1;
    private static final int LENGTH = 2;
    private static final int START_GROUP = 3;
    private static final int END_GROUP = 4;
    private static final int FIXED32 = 5;

    private static final RuntimeException STOP = new RuntimeException("not a valid protobuf message", null, false, false) {
    };
    private static final RuntimeException MERGED = new RuntimeException("a singular field appears more than once", null, false, false) {
    };

    private final byte[] buffer;
    private final GrpcConversionCharge charge;
    private final int depthOffset;
    private final int printDepthOffset;
    private final GrpcConversionCostModel model;
    // null unless the content of each Any is followed
    private final TypeRegistry typeRegistry;
    private int position;

    private GrpcProtobufCostScanner(byte[] buffer, int start, GrpcConversionCharge charge, int depthOffset, int printDepthOffset, GrpcConversionCostModel model, TypeRegistry typeRegistry) {
        this.buffer = buffer;
        this.position = start;
        this.charge = charge;
        this.depthOffset = depthOffset;
        this.printDepthOffset = printDepthOffset;
        this.model = model;
        this.typeRegistry = typeRegistry;
    }

    /**
     * Charges the message and the content of each {@code Any} it holds, at every level.
     *
     * @return false if decoding would merge a singular field that leads to an {@code Any}, or an {@code Any}
     * does not have the standard shape, so the content the printer reads is not known from the bytes alone;
     * nothing it charged should then be relied on
     */
    static boolean scanFollowingAny(byte[] bytes, Descriptors.Descriptor type, GrpcConversionCostModel model, TypeRegistry typeRegistry, GrpcConversionCharge charge) {
        GrpcProtobufCostScanner scanner = new GrpcProtobufCostScanner(bytes, 0, charge, 0, 0, model, typeRegistry);
        try {
            scanner.message(bytes.length, model.info(type), 0, -1);
        } catch (RuntimeException e) {
            if (e == MERGED) {
                return false;
            }
            if (e != STOP) {
                throw e;
            }
        }
        return true;
    }

    /**
     * @param depthOffset      how deep the message is nested inside the {@code Any} contents that hold it
     * @param printDepthOffset how deep the printer nests the message's JSON object, at most
     */
    static void scan(byte[] bytes, Descriptors.Descriptor type, GrpcConversionCostModel model, GrpcConversionCharge charge, int depthOffset, int printDepthOffset) {
        GrpcProtobufCostScanner scanner = new GrpcProtobufCostScanner(bytes, 0, charge, depthOffset, printDepthOffset, model, null);
        try {
            scanner.message(bytes.length, model.info(type), 0, -1);
        } catch (RuntimeException e) {
            if (e != STOP) {
                throw e;
            }
        }
    }

    private void message(int end, GrpcConversionCostModel.TypeInfo info, int depth, int groupNumber) {
        charge.add(info.weight);
        if (info.printsAsObject) {
            // the indentation of its closing brace
            charge.addJson(2L * (printDepthOffset + depth));
        }
        boolean followAny = typeRegistry != null && info.reachesAny;
        if (followAny && info.isAny) {
            if (!isWellFormedAny(info.type)) {
                // not the shape read from the bytes here, so its content is charged once it is decoded
                throw MERGED;
            }
            any(end, depth, groupNumber);
            return;
        }
        BitSet singularSeen = null;
        BitSet closedEnumUnknown = null;
        boolean holdsFields = false;
        long fieldMaskPrinted = 0;
        boolean fieldMaskWide = false;
        // the repeated fields already charged their list, by field index
        long lists = 0;
        BitSet moreLists = null;
        while (true) {
            if (position >= end) {
                if (groupNumber != -1) {
                    throw STOP;
                }
                return;
            }
            int tag = (int) varint(end);
            int number = tag >>> 3;
            int wireType = tag & 7;
            if (number == 0) {
                throw STOP;
            }
            if (wireType == END_GROUP) {
                if (number != groupNumber) {
                    throw STOP;
                }
                return;
            }
            Descriptors.FieldDescriptor field = info.field(number);
            if (field == null) {
                unknownField(end, number, wireType, depth);
                continue;
            }
            int kind = info.kind(field);
            int base = kind & KIND_MASK;
            boolean packed = wireType == LENGTH && (kind & PACKABLE) != 0;
            if (!packed && wireType != expectedWireType(base)) {
                // protobuf keeps a field of the wrong wire type as an unknown field
                unknownField(end, number, wireType, depth);
                continue;
            }
            if (!holdsFields) {
                charge.add(FIELD_SET);
                holdsFields = true;
            }
            if ((kind & REPEATED) == 0) {
                charge.add(FIELD_ENTRY);
            } else {
                int index = field.getIndex();
                boolean first;
                if (index < 64) {
                    first = (lists & (1L << index)) == 0;
                    lists |= 1L << index;
                } else {
                    moreLists = moreLists == null ? new BitSet() : moreLists;
                    first = !moreLists.get(index);
                    moreLists.set(index);
                }
                if (first) {
                    charge.add(REPEATED_FIELD);
                }
            }
            switch (base) {
                case MESSAGE_KIND:
                case GROUP_KIND:
                    GrpcConversionCostModel.TypeInfo child = info.child(field);
                    if (followAny && (kind & REPEATED) == 0 && child.reachesAny) {
                        if (singularSeen == null) {
                            singularSeen = new BitSet();
                        } else if (singularSeen.get(field.getIndex())) {
                            throw MERGED;
                        }
                        singularSeen.set(field.getIndex());
                    }
                    if (base == MESSAGE_KIND) {
                        int length = length(end);
                        int subEnd = position + length;
                        enter(depth);
                        message(subEnd, child, depth + 1, -1);
                    } else {
                        enter(depth);
                        message(end, child, depth + 1, number);
                    }
                    break;
                case STRING_KIND: {
                    int length = length(end);
                    string(position, length);
                    if (info.isFieldMask) {
                        // the printer joins the paths, renamed, with commas into one string it escapes into a copy
                        fieldMaskPrinted += printed(position, length) + 1;
                        fieldMaskWide |= printedWide;
                        charge.add(2L * (printedWide ? 2 : 1) * (length + 1));
                        charge.addPrintedString(fieldMaskPrinted, fieldMaskWide);
                    }
                    position += length;
                    break;
                }
                case BYTES_KIND: {
                    int length = length(end);
                    charge.add(LENGTH_DELIMITED + GrpcConversionBudget.heapTaken(length));
                    charge.addPrintedBytes(length);
                    position += length;
                    break;
                }
                case ENUM_KIND: {
                    boolean closed = (kind & CLOSED_ENUM) != 0;
                    boolean closedUnknown;
                    if (packed) {
                        int length = length(end);
                        int regionEnd = position + length;
                        closedUnknown = false;
                        while (position < regionEnd) {
                            closedUnknown |= enumValue(field, closed, (int) varint(regionEnd));
                        }
                    } else {
                        closedUnknown = enumValue(field, closed, (int) varint(end));
                    }
                    if (closedUnknown) {
                        closedEnumUnknown = chargeClosedEnumUnknown(closedEnumUnknown, field);
                    }
                    break;
                }
                default:
                    if (packed) {
                        int length = length(end);
                        charge.add(packedValues(base, position, length));
                        position += length;
                    } else if (wireType == VARINT) {
                        long value = varint(end);
                        charge.add(base == BOOL_KIND || (value >= 0 && value < 128) ? SMALL_VALUE : VALUE);
                    } else {
                        skipScalar(end, wireType);
                        charge.add(VALUE);
                    }
                    break;
            }
        }
    }

    /**
     * What the packed elements in {@code length} bytes from {@code start} decode to: each varint of one byte is
     * a value protobuf shares, any other a boxed value.
     */
    private long packedValues(int base, int start, int length) {
        switch (base) {
            case FIXED32_KIND:
                return VALUE * (length / 4);
            case FIXED64_KIND:
                return VALUE * (length / 8);
            case BOOL_KIND:
                long count = 0;
                for (int i = start; i < start + length; i++) {
                    if (buffer[i] >= 0) {
                        count++;
                    }
                }
                return SMALL_VALUE * count;
            default:
                long small = 0;
                long boxed = 0;
                boolean continued = false;
                for (int i = start; i < start + length; i++) {
                    if (buffer[i] >= 0) {
                        if (continued) {
                            boxed++;
                        } else {
                            small++;
                        }
                        continued = false;
                    } else {
                        continued = true;
                    }
                }
                return SMALL_VALUE * small + VALUE * boxed;
        }
    }

    /**
     * Charges a string of {@code length} bytes from {@code start}: a string with any character above one byte
     * holds two bytes for each character, and a large one whole heap regions.
     */
    private void string(int start, int length) {
        boolean wide = false;
        for (int i = start; i < start + length; i++) {
            if (buffer[i] < 0) {
                wide = true;
                break;
            }
        }
        charge.add(LENGTH_DELIMITED + GrpcConversionBudget.heapTaken(wide ? 2L * length : length));
        charge.noteWideString(wide);
    }

    /**
     * The characters Gson escapes the string of {@code length} bytes from {@code start} into: six for a
     * control character, one of {@code <>&='}, or a line or paragraph separator; two for a quote or a
     * backslash, or a character of four bytes; one for any other character, and for each byte that is not
     * part of a well-formed character, which decodes as a replacement character. Sets {@link #printedWide}
     * to whether any character is above one byte.
     */
    private long printed(int start, int length) {
        int end = start + length;
        long printed = 0;
        boolean wide = false;
        int i = start;
        while (i < end) {
            int b = buffer[i] & 0xFF;
            if (b < 0x80) {
                printed += b < 0x20 || b == '<' || b == '>' || b == '&' || b == '=' || b == '\'' ? 6 : b == '"' || b == '\\' ? 2 : 1;
                i++;
                continue;
            }
            int following = wellFormedFollowing(i, end);
            if (following < 0) {
                printed++;
                wide = true;
                i++;
            } else {
                boolean separator = b == 0xE2 && (buffer[i + 1] & 0xFF) == 0x80 && ((buffer[i + 2] & 0xFF) == 0xA8 || (buffer[i + 2] & 0xFF) == 0xA9);
                printed += separator ? 6 : following == 3 ? 2 : 1;
                wide |= following > 1 || b >= 0xC4;
                i += following + 1;
            }
        }
        printedWide = wide;
        return printed;
    }

    /**
     * How many continuation bytes the well-formed character whose first byte is at {@code i} has, or -1 if
     * the bytes from {@code i} are not a well-formed character.
     */
    private int wellFormedFollowing(int i, int end) {
        int b = buffer[i] & 0xFF;
        int following;
        int low = 0x80;
        int high = 0xBF;
        if (b >= 0xC2 && b <= 0xDF) {
            following = 1;
        } else if (b >= 0xE0 && b <= 0xEF) {
            following = 2;
            low = b == 0xE0 ? 0xA0 : low;
            high = b == 0xED ? 0x9F : high;
        } else if (b >= 0xF0 && b <= 0xF4) {
            following = 3;
            low = b == 0xF0 ? 0x90 : low;
            high = b == 0xF4 ? 0x8F : high;
        } else {
            return -1;
        }
        if (i + following >= end) {
            return -1;
        }
        int second = buffer[i + 1] & 0xFF;
        if (second < low || second > high) {
            return -1;
        }
        for (int k = 2; k <= following; k++) {
            if ((buffer[i + k] & 0xC0) != 0x80) {
                return -1;
            }
        }
        return following;
    }

    /**
     * Charges one enum element: a declared value is shared, a number an open enum declares no value for gets
     * a value descriptor of its own, and one a closed enum declares no value for is kept as an unknown value.
     *
     * @return whether a closed enum declares no value for it, which decoding keeps in an unknown field
     */
    private boolean enumValue(Descriptors.FieldDescriptor field, boolean closed, int number) {
        Descriptors.EnumDescriptor type = field.getEnumType();
        if (type.findValueByNumber(number) != null) {
            charge.add(SMALL_VALUE);
            return false;
        }
        if (closed) {
            charge.add(VALUE);
            return true;
        }
        charge.add(SMALL_VALUE);
        charge.addUnknownEnumValue(type, number);
        return false;
    }

    /**
     * Charges the unknown field a message keeps for the numbers a closed enum field declares no value for,
     * once for each field of each message.
     */
    private BitSet chargeClosedEnumUnknown(BitSet charged, Descriptors.FieldDescriptor field) {
        BitSet seen = charged == null ? new BitSet() : charged;
        if (!seen.get(field.getIndex())) {
            seen.set(field.getIndex());
            charge.add(UNKNOWN_FIELD);
        }
        return seen;
    }

    private static boolean isWellFormedAny(Descriptors.Descriptor any) {
        Descriptors.FieldDescriptor typeUrl = any.findFieldByNumber(1);
        Descriptors.FieldDescriptor value = any.findFieldByNumber(2);
        return typeUrl != null && value != null && any.getFieldCount() == 2
            && typeUrl.getType() == Descriptors.FieldDescriptor.Type.STRING && !typeUrl.isRepeated()
            && value.getType() == Descriptors.FieldDescriptor.Type.BYTES && !value.isRepeated();
    }

    /**
     * An {@code Any}: its own fields, then its content as the printer decodes it, from the last type URL
     * and the last value, which are what decoding keeps.
     */
    private void any(int end, int depth, int groupNumber) {
        int typeUrlStart = -1;
        int typeUrlLength = 0;
        int valueStart = -1;
        int valueLength = 0;
        boolean holdsFields = false;
        while (true) {
            if (position >= end) {
                if (groupNumber != -1) {
                    throw STOP;
                }
                break;
            }
            int tag = (int) varint(end);
            int number = tag >>> 3;
            int wireType = tag & 7;
            if (number == 0) {
                throw STOP;
            }
            if (wireType == END_GROUP) {
                if (number != groupNumber) {
                    throw STOP;
                }
                break;
            }
            if ((number == 1 || number == 2) && wireType == LENGTH) {
                int length = length(end);
                if (number == 1) {
                    typeUrlStart = position;
                    typeUrlLength = length;
                } else {
                    valueStart = position;
                    valueLength = length;
                }
                if (!holdsFields) {
                    charge.add(FIELD_SET);
                    holdsFields = true;
                }
                charge.add(FIELD_ENTRY);
                if (number == 1) {
                    string(position, length);
                    // the printer escapes the type URL into a copy
                    charge.addPrintedString(printed(position, length), printedWide);
                } else {
                    charge.add(LENGTH_DELIMITED + GrpcConversionBudget.heapTaken(length));
                }
                position += length;
            } else {
                unknownField(end, number, wireType, depth);
            }
        }
        if (typeUrlLength == 0) {
            // the printer writes the empty Any, or rejects it
            return;
        }
        Descriptors.Descriptor contentType;
        try {
            contentType = model.contentType(typeRegistry, buffer, typeUrlStart, typeUrlLength);
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            return;
        }
        if (contentType == null) {
            return;
        }
        GrpcConversionCharge.checkDepth(depthOffset + depth + 1);
        // the decoded value, and the copy the printer decodes the content from
        charge.add(LENGTH_DELIMITED + 2 * GrpcConversionBudget.heapTaken(valueLength));
        int contentStart = valueStart < 0 ? 0 : valueStart;
        GrpcProtobufCostScanner content = new GrpcProtobufCostScanner(buffer, contentStart, charge, depthOffset + depth + 1, printDepthOffset + depth, model, typeRegistry);
        try {
            content.message(contentStart + valueLength, model.info(contentType), 0, -1);
        } catch (RuntimeException e) {
            // content protobuf cannot read is rejected by the printer, not by this scan
            if (e != STOP) {
                throw e;
            }
        }
    }

    // set by printed(...) to whether the string it counted holds a character above one byte
    private boolean printedWide;

    private void enter(int depth) {
        if (depth + 1 > GrpcConversionBudget.MAX_NESTING_DEPTH) {
            // protobuf rejects this itself
            throw STOP;
        }
        GrpcConversionCharge.checkDepth(depthOffset + depth + 1);
    }

    private void unknownField(int end, int number, int wireType, int depth) {
        charge.add(UNKNOWN_FIELD);
        switch (wireType) {
            case VARINT:
            case FIXED64:
            case FIXED32:
                skipScalar(end, wireType);
                break;
            case LENGTH:
                int length = length(end);
                position += length;
                if (length > 0) {
                    charge.add(LENGTH_DELIMITED + GrpcConversionBudget.heapTaken(length));
                }
                break;
            case START_GROUP:
                enter(depth);
                unknownGroup(end, number, depth + 1);
                break;
            default:
                throw STOP;
        }
    }

    private void unknownGroup(int end, int groupNumber, int depth) {
        while (true) {
            if (position >= end) {
                throw STOP;
            }
            int tag = (int) varint(end);
            int number = tag >>> 3;
            int wireType = tag & 7;
            if (number == 0) {
                throw STOP;
            }
            if (wireType == END_GROUP) {
                if (number != groupNumber) {
                    throw STOP;
                }
                return;
            }
            unknownField(end, number, wireType, depth);
        }
    }

    private void skipScalar(int end, int wireType) {
        switch (wireType) {
            case VARINT:
                varint(end);
                break;
            case FIXED64:
                skip(end, 8);
                break;
            case FIXED32:
                skip(end, 4);
                break;
            default:
                throw STOP;
        }
    }

    private void skip(int end, int count) {
        if (end - position < count) {
            throw STOP;
        }
        position += count;
    }

    private int length(int end) {
        long length = varint(end);
        if (length < 0 || length > end - position) {
            throw STOP;
        }
        return (int) length;
    }

    private long varint(int end) {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (position >= end) {
                throw STOP;
            }
            byte b = buffer[position++];
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw STOP;
    }

    private static int expectedWireType(int base) {
        switch (base) {
            case MESSAGE_KIND:
            case STRING_KIND:
            case BYTES_KIND:
                return LENGTH;
            case GROUP_KIND:
                return START_GROUP;
            case FIXED64_KIND:
                return FIXED64;
            case FIXED32_KIND:
                return FIXED32;
            default:
                return VARINT;
        }
    }
}
