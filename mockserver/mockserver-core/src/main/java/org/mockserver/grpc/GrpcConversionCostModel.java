package org.mockserver.grpc;

import com.google.protobuf.Descriptors;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The weights the conversion scanners charge against a {@link GrpcConversionBudget}: at least the bytes protobuf
 * and protobuf's JSON parser keep for each part of a message, and what each message type can cost at most per
 * byte of input, so a message that cannot reach its limit is converted without being scanned.
 * <p>
 * A message's weight follows what its descriptor declares, as the memory of protobuf's decoded message does.
 */
final class GrpcConversionCostModel {

    static final String ANY = "google.protobuf.Any";
    static final String FIELD_MASK = "google.protobuf.FieldMask";
    static final String STRUCT = "google.protobuf.Struct";
    static final String VALUE_TYPE = "google.protobuf.Value";
    static final String LIST_VALUE = "google.protobuf.ListValue";
    /**
     * the types protobuf's JSON format writes as a JSON scalar rather than an object of their fields
     */
    static final Set<String> SCALAR_JSON_TYPES = Set.of(
        "google.protobuf.BoolValue",
        "google.protobuf.Int32Value",
        "google.protobuf.UInt32Value",
        "google.protobuf.Int64Value",
        "google.protobuf.UInt64Value",
        "google.protobuf.StringValue",
        "google.protobuf.BytesValue",
        "google.protobuf.FloatValue",
        "google.protobuf.DoubleValue",
        "google.protobuf.Timestamp",
        "google.protobuf.Duration",
        "google.protobuf.FieldMask"
    );

    // a decoded message, with the reference that holds it
    static final long MESSAGE = 72;
    static final long PER_ONEOF = 8;
    static final long PER_DECLARED_FIELD = 1;
    // the map of fields a message keeps once it holds any field
    static final long FIELD_SET = 160;
    // a singular field in that map
    static final long FIELD_ENTRY = 32;
    // a repeated field in that map, with its list
    static final long REPEATED_FIELD = 136;
    // a boxed value, with the reference that holds it
    static final long VALUE = 32;
    // a value protobuf shares, a one-byte varint, a bool or a declared enum value, so only its reference
    static final long SMALL_VALUE = 8;
    // a string or bytes before its content
    static final long LENGTH_DELIMITED = 56;
    // an unknown field is kept in a sorted map of its own, with a list of its values
    static final long UNKNOWN_FIELD = 200;
    // protobuf creates a value descriptor, named after its enum, for each distinct number an open enum declares no value for
    static final long UNKNOWN_ENUM_VALUE = 384;
    // the distinct numbers whose varint is one byte, which can each cost an unknown enum value per byte
    private static final long ONE_BYTE_NUMBERS = 128;
    // the distinct numbers JSON can write in two characters or fewer
    private static final long SHORT_JSON_NUMBERS = 110;

    // the JSON tree protobuf's JSON parser builds before it decodes anything
    static final long JSON_OBJECT = 128;
    static final long JSON_MEMBER = 104;
    static final long JSON_ARRAY = 104;
    static final long JSON_PRIMITIVE = 24;
    static final long JSON_NUMBER = 88;
    static final long JSON_STRING = 72;
    // for each Any a character is inside: the copy of the Any's JSON, which escaping can make six times as long,
    // twice over, the most protobuf bytes a character encodes to, and its type URL encoded again
    private static final long ANY_LEVEL_PER_CHARACTER = 2 * 6 + 10 + 2;
    // a byte of a field mask's paths, the renamed and joined paths, and the printer's copy of them: six
    // characters of two bytes, three times over for the writer's spare capacity and the string made from it,
    // and twice that for whole heap regions
    static final long PRINTED_STRING_PER_BYTE = 2 + 2 * 2 + 2 * 3 * 6 * 2;
    // a bytes byte and the printer's copy of it, with its base64 builder and string, twice for whole regions
    static final long PRINTED_BYTES_PER_BYTE = 1 + 2 * 1 + 2 * 2 * 4 / 3 + 1;
    static final long PRINTER_COPY_BASE = 32;
    // the copy the JSON reader makes of the largest string it reads: three characters of two bytes for each
    // character, twice that for whole heap regions
    static final long READ_COPY_PER_CHARACTER = 2 * 3 * 2;
    static final long READ_COPY_BASE = 2 * 2 * 2;

    // how the protobuf scan reads each field, by field index
    static final int KIND_MASK = 0x0F;
    static final int MESSAGE_KIND = 1;
    static final int GROUP_KIND = 2;
    static final int STRING_KIND = 3;
    static final int BYTES_KIND = 4;
    static final int ENUM_KIND = 5;
    static final int VARINT_KIND = 6;
    static final int BOOL_KIND = 7;
    static final int FIXED32_KIND = 8;
    static final int FIXED64_KIND = 9;
    static final int REPEATED = 0x10;
    static final int PACKABLE = 0x20;
    static final int CLOSED_ENUM = 0x40;
    // field numbers below this are looked up in an array rather than searched for
    private static final int DIRECT_FIELD_NUMBERS = 1024;

    // the files the type registry was built from, or null if they are not known
    private final List<Descriptors.FileDescriptor> registeredFiles;
    private volatile AnyContent anyContent;
    private final ConcurrentHashMap<Descriptors.Descriptor, Reach> reachCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Descriptors.Descriptor, Map<String, Descriptors.FieldDescriptor>> jsonNames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Descriptors.Descriptor, List<Descriptors.FieldDescriptor>> anyReachingFields = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Descriptors.Descriptor, TypeInfo> typeInfo = new ConcurrentHashMap<>();
    // the type converted last, so a run of conversions of one type looks nothing up
    private volatile Reach lastReach;
    // the content types of recently seen Any type URLs, by the URL's bytes
    private final ContentType[] contentTypes = new ContentType[CONTENT_TYPE_SLOTS];
    private static final int CONTENT_TYPE_SLOTS = 64;

    /**
     * The type {@code registry} names by the type URL in {@code length} bytes of {@code buffer} from
     * {@code start}, or null; a URL seen recently is matched by its bytes, without decoding it.
     */
    Descriptors.Descriptor contentType(com.google.protobuf.TypeRegistry registry, byte[] buffer, int start, int length) throws com.google.protobuf.InvalidProtocolBufferException {
        int hash = 1;
        for (int i = start; i < start + length; i++) {
            hash = 31 * hash + buffer[i];
        }
        int slot = (hash ^ (hash >>> 16)) & (CONTENT_TYPE_SLOTS - 1);
        ContentType cached = contentTypes[slot];
        if (cached != null && Arrays.equals(cached.url, 0, cached.url.length, buffer, start, start + length)) {
            return cached.type;
        }
        Descriptors.Descriptor type = registry.getDescriptorForTypeUrl(new String(buffer, start, length, java.nio.charset.StandardCharsets.UTF_8));
        if (type != null) {
            contentTypes[slot] = new ContentType(Arrays.copyOfRange(buffer, start, start + length), type);
        }
        return type;
    }

    private static final class ContentType {
        private final byte[] url;
        private final Descriptors.Descriptor type;

        private ContentType(byte[] url, Descriptors.Descriptor type) {
            this.url = url;
            this.type = type;
        }
    }

    GrpcConversionCostModel() {
        this(null);
    }

    GrpcConversionCostModel(Collection<Descriptors.FileDescriptor> registeredFiles) {
        this.registeredFiles = registeredFiles == null ? null : List.copyOf(registeredFiles);
    }

    boolean reachesAny(Descriptors.Descriptor type) {
        return reach(type).reachesAny;
    }

    /**
     * Whether the JSON of {@code type} may hold a character above one byte in a name it prints.
     */
    boolean printsWideNames(Descriptors.Descriptor type) {
        return reach(type).wideNames;
    }

    /**
     * What the protobuf scan needs for each message it walks.
     */
    TypeInfo info(Descriptors.Descriptor type) {
        TypeInfo info = typeInfo.get(type);
        if (info == null) {
            info = new TypeInfo(this, type);
            typeInfo.put(type, info);
        }
        return info;
    }

    static final class TypeInfo {
        private final GrpcConversionCostModel model;
        final Descriptors.Descriptor type;
        final long weight;
        final boolean printsAsObject;
        final boolean reachesAny;
        final boolean isAny;
        final boolean isFieldMask;
        private final Descriptors.FieldDescriptor[] byNumber;
        // the kind and flags of each field, by its index
        private final byte[] kinds;
        // the type of each message field, by its index, filled in as each is first needed
        private final TypeInfo[] children;

        private TypeInfo(GrpcConversionCostModel model, Descriptors.Descriptor type) {
            this.model = model;
            this.type = type;
            this.weight = weight(type);
            this.printsAsObject = printsAsObject(type);
            this.reachesAny = model.reachesAny(type);
            this.isAny = ANY.equals(type.getFullName());
            this.isFieldMask = FIELD_MASK.equals(type.getFullName());
            List<Descriptors.FieldDescriptor> fields = type.getFields();
            int highest = 0;
            for (Descriptors.FieldDescriptor field : fields) {
                highest = Math.max(highest, field.getNumber());
            }
            this.byNumber = new Descriptors.FieldDescriptor[Math.min(highest, DIRECT_FIELD_NUMBERS - 1) + 1];
            this.kinds = new byte[fields.size()];
            this.children = new TypeInfo[fields.size()];
            for (Descriptors.FieldDescriptor field : fields) {
                if (field.getNumber() < byNumber.length) {
                    byNumber[field.getNumber()] = field;
                }
                kinds[field.getIndex()] = (byte) kindOf(field);
            }
        }

        Descriptors.FieldDescriptor field(int number) {
            return number >= 0 && number < byNumber.length ? byNumber[number] : type.findFieldByNumber(number);
        }

        int kind(Descriptors.FieldDescriptor field) {
            return kinds[field.getIndex()];
        }

        TypeInfo child(Descriptors.FieldDescriptor field) {
            TypeInfo child = children[field.getIndex()];
            if (child == null) {
                child = model.info(field.getMessageType());
                children[field.getIndex()] = child;
            }
            return child;
        }

        private static int kindOf(Descriptors.FieldDescriptor field) {
            int kind;
            switch (field.getType()) {
                case MESSAGE:
                    kind = MESSAGE_KIND;
                    break;
                case GROUP:
                    kind = GROUP_KIND;
                    break;
                case STRING:
                    kind = STRING_KIND;
                    break;
                case BYTES:
                    kind = BYTES_KIND;
                    break;
                case ENUM:
                    kind = ENUM_KIND | (field.legacyEnumFieldTreatedAsClosed() ? CLOSED_ENUM : 0);
                    break;
                case BOOL:
                    kind = BOOL_KIND;
                    break;
                case DOUBLE:
                case FIXED64:
                case SFIXED64:
                    kind = FIXED64_KIND;
                    break;
                case FLOAT:
                case FIXED32:
                case SFIXED32:
                    kind = FIXED32_KIND;
                    break;
                default:
                    kind = VARINT_KIND;
                    break;
            }
            return kind | (field.isRepeated() ? REPEATED : 0) | (field.isPackable() ? PACKABLE : 0);
        }
    }

    /**
     * The message fields of {@code type} through which a {@code google.protobuf.Any} can be reached.
     */
    List<Descriptors.FieldDescriptor> anyReachingFields(Descriptors.Descriptor type) {
        return anyReachingFields.computeIfAbsent(type, t -> {
            List<Descriptors.FieldDescriptor> fields = new ArrayList<>();
            for (Descriptors.FieldDescriptor field : t.getFields()) {
                if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE && reachesAny(field.getMessageType())) {
                    fields.add(field);
                }
            }
            return Collections.unmodifiableList(fields);
        });
    }

    static boolean hasSpecialJson(String fullName) {
        return ANY.equals(fullName) || SCALAR_JSON_TYPES.contains(fullName) || STRUCT.equals(fullName) || VALUE_TYPE.equals(fullName) || LIST_VALUE.equals(fullName);
    }

    /**
     * Whether the printer writes a message of this type as {@code {...}}, its closing brace on a line of its
     * own, indented two spaces for each level it is nested.
     */
    static boolean printsAsObject(Descriptors.Descriptor type) {
        return !type.getOptions().getMapEntry() && !hasSpecialJson(type.getFullName());
    }

    static long weight(Descriptors.Descriptor type) {
        return MESSAGE + PER_ONEOF * type.getOneofCount() + PER_DECLARED_FIELD * type.getFieldCount();
    }

    /**
     * What protobuf keeps for one number of {@code type} it declares no value for: a value descriptor, whose
     * name and full name repeat the enum's.
     */
    static long unknownEnumValue(Descriptors.EnumDescriptor type) {
        return UNKNOWN_ENUM_VALUE + type.getFullName().length() + 2L * type.getName().length();
    }

    /**
     * The most the scan can charge a protobuf message of {@code size} bytes of this type, known without
     * scanning it, or {@link Long#MAX_VALUE} for a type that reaches an {@code Any}: each charge is set
     * against bytes no other charge is set against, a nested message's against its tag and length, a field's
     * against its tag and value, and the numbers of an open enum that fit in one byte against the base.
     */
    long protobufBound(Descriptors.Descriptor type, long size) {
        Reach reach = reach(type);
        return reach.reachesAny ? Long.MAX_VALUE : bound(reach.protobufBase, size, reach.protobufPerByte);
    }

    /**
     * Like {@link #protobufBound}, for JSON: no field's value costs more per character than the most its type
     * is charged for its shortest JSON, with the name or separator that comes with it.
     */
    long jsonBound(Descriptors.Descriptor type, long size) {
        Reach reach = reach(type);
        return reach.reachesAny ? Long.MAX_VALUE : bound(reach.jsonBase, size, reach.jsonPerCharacter);
    }

    /**
     * Like {@link #jsonBound(Descriptors.Descriptor, long)}, and for a type that reaches an {@code Any} when the
     * types its content can name are known: an {@code Any} with content names its type in a member whose name
     * has an {@code @} or an escape, so there are no more of them than those characters, each costs at most
     * what any registered type can, and each character is inside no more of them than that.
     */
    long jsonBound(Descriptors.Descriptor type, String json) {
        Reach reach = reach(type);
        if (!reach.reachesAny) {
            return bound(reach.jsonBase, json.length(), reach.jsonPerCharacter);
        }
        AnyContent content = anyContent();
        if (content == null) {
            return Long.MAX_VALUE;
        }
        long anys = count(json, '@') + count(json, '\\');
        long levels = Math.min(anys, GrpcConversionBudget.MAX_NESTING_DEPTH);
        long perCharacter = saturatedAdd(Math.max(reach.jsonPerCharacter, content.jsonPerCharacter), 4 + levels * ANY_LEVEL_PER_CHARACTER);
        long base = saturatedAdd(reach.jsonBase, GrpcConversionBudget.saturatedMultiply(anys, content.perAny));
        return bound(base, json.length(), perCharacter);
    }

    private static long count(String text, char c) {
        long count = 0;
        for (int i = text.indexOf(c); i >= 0; i = text.indexOf(c, i + 1)) {
            count++;
        }
        return count;
    }

    private AnyContent anyContent() {
        AnyContent content = anyContent;
        if (content == null && registeredFiles != null) {
            content = new AnyContent(registeredFiles);
            anyContent = content;
        }
        return content;
    }

    /**
     * The most any type an {@code Any} can name costs: every message type of the registered files and of the
     * files they depend on, as the type registry holds.
     */
    private static final class AnyContent {
        private final long jsonPerCharacter;
        private final long perAny;

        private AnyContent(List<Descriptors.FileDescriptor> registeredFiles) {
            Set<String> seenFiles = new HashSet<>();
            Deque<Descriptors.FileDescriptor> files = new ArrayDeque<>(registeredFiles);
            Deque<Descriptors.Descriptor> types = new ArrayDeque<>();
            while (!files.isEmpty()) {
                Descriptors.FileDescriptor file = files.poll();
                if (seenFiles.add(file.getFullName())) {
                    files.addAll(file.getDependencies());
                    types.addAll(file.getMessageTypes());
                }
            }
            long rate = 0;
            long maxWeight = 0;
            long unknownEnumValue = 0;
            while (!types.isEmpty()) {
                Descriptors.Descriptor type = types.poll();
                types.addAll(type.getNestedTypes());
                rate = Math.max(rate, jsonPerCharacter(type));
                maxWeight = Math.max(maxWeight, weight(type));
                for (Descriptors.FieldDescriptor field : type.getFields()) {
                    if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM && !field.legacyEnumFieldTreatedAsClosed()) {
                        unknownEnumValue = Math.max(unknownEnumValue, unknownEnumValue(field.getEnumType()));
                    }
                }
            }
            if (unknownEnumValue > 0) {
                // a one-character number an open enum declares no value for, with the comma after it
                rate = Math.max(rate, ceilingDivide(JSON_NUMBER + 1 + SMALL_VALUE + unknownEnumValue, 2));
            }
            this.jsonPerCharacter = rate;
            // the Any with its encoded value; its object, @type and value members; the content message;
            // and the framing of its type URL encoded again at each level
            this.perAny = MESSAGE + 2 * PER_DECLARED_FIELD + FIELD_SET + 2 * FIELD_ENTRY + 2 * LENGTH_DELIMITED
                + 3 * JSON_OBJECT + 3 * JSON_MEMBER + JSON_STRING + 10
                + maxWeight + FIELD_SET + 2 * FIELD_ENTRY + 2 * VALUE + REPEATED_FIELD
                + 4L * GrpcConversionBudget.MAX_NESTING_DEPTH;
        }
    }

    /**
     * The most a field of {@code type} is charged for one character of its JSON, in the scanner's own terms:
     * each member as if the first of its object, each element as the first of its array, with no comma
     * before it, or as any other, with one. A {@code Struct} or {@code ListValue} is written as the object or
     * array of its one field, whose brackets are charged with it, so its first entry or element has nothing
     * but its own characters to share its charge with.
     */
    private static long jsonPerCharacter(Descriptors.Descriptor type) {
        // a member the type does not declare, of a one-character name and number, and the object or array it may hold
        long most = Math.max(JSON_OBJECT / 2, ceilingDivide(JSON_MEMBER + 2 + JSON_NUMBER + 1, 3));
        String fullName = type.getFullName();
        boolean listValue = LIST_VALUE.equals(fullName);
        boolean struct = STRUCT.equals(fullName);
        for (Descriptors.FieldDescriptor field : type.getFields()) {
            long name = Math.min(field.getName().length(), field.getJsonName().length());
            // a name needs no quotes, as protobuf's parser reads JSON leniently
            long member = JSON_MEMBER + 2 * name + FIELD_SET;
            if (field.isMapField()) {
                Descriptors.Descriptor entry = field.getMessageType();
                long container = member + REPEATED_FIELD + JSON_OBJECT;
                long brackets = name + 2;
                if (!struct) {
                    most = Math.max(most, ceilingDivide(container, brackets));
                }
                // a key of one character, with its colon
                long entryCost = JSON_MEMBER + 4 + weight(entry) + FIELD_SET + 2 * FIELD_ENTRY + LENGTH_DELIMITED;
                for (long[] form : forms(entry.findFieldByName("value"))) {
                    most = Math.max(most, ceilingDivide(entryCost + form[0], form[1] + 3));
                    most = Math.max(most, struct
                        ? ceilingDivide(entryCost + form[0], form[1] + 2)
                        : ceilingDivide(container + entryCost + form[0], brackets + form[1] + 2));
                }
            } else if (field.isRepeated()) {
                long container = member + REPEATED_FIELD + JSON_ARRAY;
                long brackets = name + 2;
                if (!listValue) {
                    most = Math.max(most, ceilingDivide(container, brackets));
                }
                for (long[] form : forms(field)) {
                    most = Math.max(most, ceilingDivide(form[0], form[1] + 1));
                    most = Math.max(most, listValue
                        ? ceilingDivide(form[0], form[1])
                        : ceilingDivide(container + form[0], brackets + form[1]));
                }
            } else {
                for (long[] form : forms(field)) {
                    most = Math.max(most, ceilingDivide(member + FIELD_ENTRY + form[0], name + 1 + form[1]));
                }
            }
        }
        return most;
    }

    /**
     * The ways a value of {@code field} can be written, each as its charge, in the JSON tree and the message,
     * and its fewest characters.
     */
    private static long[][] forms(Descriptors.FieldDescriptor field) {
        // a one-character string, kept in the tree and in the message, and the reader's copy of it
        long primitive = JSON_STRING + 2 + LENGTH_DELIMITED + 2 + READ_COPY_PER_CHARACTER;
        if (field == null) {
            return new long[][]{{primitive, 1}};
        }
        if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
            if (field.getEnumType().isClosed()) {
                return new long[][]{{primitive, 1}};
            }
            // a number the enum declares no value for, of the three characters all but the shortest numbers take
            return new long[][]{{primitive, 1}, {JSON_NUMBER + 3 + SMALL_VALUE + unknownEnumValue(field.getEnumType()), 3}};
        }
        if (field.getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            return new long[][]{{primitive, 1}};
        }
        return forms(field.getMessageType());
    }

    /**
     * The ways a message of {@code type} can be written, as {@link #forms(Descriptors.FieldDescriptor)}.
     */
    private static long[][] forms(Descriptors.Descriptor type) {
        long primitive = JSON_STRING + 2 + LENGTH_DELIMITED + 2 + READ_COPY_PER_CHARACTER;
        long weight = weight(type);
        String fullName = type.getFullName();
        if (VALUE_TYPE.equals(fullName)) {
            long value = weight + FIELD_SET + FIELD_ENTRY;
            Descriptors.FieldDescriptor structValue = type.findFieldByName("struct_value");
            Descriptors.FieldDescriptor listValue = type.findFieldByName("list_value");
            long struct = structValue != null && structValue.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE ? weight(structValue.getMessageType()) + FIELD_SET + REPEATED_FIELD : 0;
            long list = listValue != null && listValue.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE ? weight(listValue.getMessageType()) + FIELD_SET + REPEATED_FIELD : 0;
            return new long[][]{{value + struct + JSON_OBJECT, 2}, {value + list + JSON_ARRAY, 2}, {value + primitive, 1}};
        }
        if (STRUCT.equals(fullName) || LIST_VALUE.equals(fullName)) {
            return new long[][]{{weight + FIELD_SET + REPEATED_FIELD + JSON_OBJECT, 2}, {primitive, 1}};
        }
        if (SCALAR_JSON_TYPES.contains(fullName)) {
            long scalar = weight + FIELD_SET + 2 * FIELD_ENTRY + 2 * VALUE;
            return new long[][]{{scalar + primitive, 1}, {scalar + JSON_OBJECT, 2}};
        }
        if (ANY.equals(fullName)) {
            return new long[][]{{weight + FIELD_SET + 2 * FIELD_ENTRY + 2 * LENGTH_DELIMITED + JSON_OBJECT, 2}, {primitive, 1}};
        }
        return new long[][]{{weight + JSON_OBJECT, 2}, {primitive, 1}};
    }

    private static long ceilingDivide(long dividend, long divisor) {
        return (dividend + divisor - 1) / divisor;
    }

    /**
     * The most characters of JSON one byte of a message of this type can print as: an element of a packed
     * enum is one byte, printed as its value's name in quotes, followed by a comma and a space; 0 when the
     * type reaches no enum.
     */
    long enumJsonPerByte(Descriptors.Descriptor type) {
        return enumJsonPerByte(reach(type));
    }

    long enumJsonPerByte(Reach reach) {
        int longest = reach.longestEnumName;
        return longest == 0 ? 0 : longest + 4;
    }

    /**
     * Whether a message of {@code size} bytes of this type can be neither over the limits of {@code budget}
     * nor large enough to be reserved, decoded or printed, so it needs no scan and no check as its JSON
     * grows. For the budget small messages share, the largest such size is kept, so the check is one
     * comparison.
     */
    boolean fitsUnchecked(Reach reach, long size, GrpcConversionBudget budget) {
        if (reach.reachesAny) {
            return false;
        }
        Unchecked unchecked = reach.unchecked;
        if (unchecked != null && unchecked.budget == budget) {
            return size <= unchecked.largest;
        }
        long largest = largestUnchecked(reach, budget);
        if (budget.isShared()) {
            reach.unchecked = new Unchecked(budget, largest);
        }
        return size <= largest;
    }

    private long largestUnchecked(Reach reach, GrpcConversionBudget budget) {
        long memory = Math.min(budget.memoryLimit(), budget.reserveThreshold() - 1) - reach.protobufBase;
        // the braces of the message itself, with nothing in them
        long printed = Math.min(budget.jsonLimit(), budget.reserveThreshold() / 2 - 1) / printedJsonPerByte(reach) - 1;
        return memory < 0 ? -1 : Math.min(memory / reach.protobufPerByte, printed);
    }

    /**
     * The most characters of JSON one byte of a message of this type can print as, a message of {@code n}
     * bytes printing as no more than {@code n + 1} times this: each field of at least one byte prints as one
     * line, indented two spaces for each level, as many levels as the type nests, with its name, the longest
     * an enum value's name or another value prints as for its bytes, and the braces of a message it holds.
     */
    long printedJsonPerByte(Descriptors.Descriptor type) {
        return printedJsonPerByte(reach(type));
    }

    private static long printedJsonPerByte(Reach reach) {
        return 4L * (reach.maxDepth + 2) + reach.longestFieldName + reach.longestEnumName + 64;
    }

    private static int longestEnumName(Descriptors.Descriptor type) {
        int longest = 0;
        for (Descriptors.FieldDescriptor field : type.getFields()) {
            if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
                for (Descriptors.EnumValueDescriptor value : field.getEnumType().getValues()) {
                    longest = Math.max(longest, value.getName().length());
                }
            }
        }
        return longest;
    }

    /**
     * Whether the indentation the scan would count for a protobuf message of {@code size} bytes of this type
     * cannot exceed {@code jsonLimit}: each message below the top one costs at least two bytes, and is
     * indented two spaces for each level, at most as many levels as the type nests.
     */
    boolean indentationCannotExceed(Descriptors.Descriptor type, long size, long jsonLimit) {
        return bound(0, size, reach(type).maxDepth) <= jsonLimit;
    }

    private static long bound(long base, long size, long perUnit) {
        return saturatedAdd(base, GrpcConversionBudget.saturatedMultiply(size, perUnit));
    }

    private static long saturatedAdd(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    Map<String, Descriptors.FieldDescriptor> jsonFieldNames(Descriptors.Descriptor type) {
        return jsonNames.computeIfAbsent(type, t -> {
            Map<String, Descriptors.FieldDescriptor> names = new HashMap<>();
            for (Descriptors.FieldDescriptor field : t.getFields()) {
                names.put(field.getName(), field);
                names.put(field.getJsonName(), field);
            }
            return names;
        });
    }

    Reach reach(Descriptors.Descriptor root) {
        Reach last = lastReach;
        if (last != null && last.root == root) {
            return last;
        }
        Reach cached = reachCache.get(root);
        if (cached == null) {
            cached = computeReach(root);
            reachCache.put(root, cached);
        }
        lastReach = cached;
        return cached;
    }

    private static Reach computeReach(Descriptors.Descriptor root) {
        long maxWeight = 0;
        long jsonPerCharacter = 0;
        // a field's first element, an empty string; a packed element of two bytes; an unknown field
        long perByte = Math.max(Math.max(VALUE / 2, (UNKNOWN_FIELD + 1) / 2), (REPEATED_FIELD + LENGTH_DELIMITED + 1) / 2);
        int longestEnumName = 0;
        int longestFieldName = 0;
        boolean reachesAny = false;
        boolean nests = false;
        boolean printsStrings = false;
        boolean printsBytes = false;
        boolean wideNames = false;
        long closedEnumFields = 0;
        long closedEnumPerByte = 0;
        Map<Descriptors.EnumDescriptor, Long> openEnums = new HashMap<>();
        Set<Descriptors.Descriptor> seen = new HashSet<>();
        Deque<Descriptors.Descriptor> pending = new ArrayDeque<>();
        pending.add(root);
        seen.add(root);
        while (!pending.isEmpty()) {
            Descriptors.Descriptor type = pending.poll();
            maxWeight = Math.max(maxWeight, weight(type));
            jsonPerCharacter = Math.max(jsonPerCharacter, jsonPerCharacter(type));
            longestEnumName = Math.max(longestEnumName, longestEnumName(type));
            // the only strings the printer escapes into a copy: a field mask's paths and an Any's type URL
            printsStrings |= FIELD_MASK.equals(type.getFullName()) || ANY.equals(type.getFullName());
            for (Descriptors.FieldDescriptor field : type.getFields()) {
                longestFieldName = Math.max(longestFieldName, Math.max(field.getName().length(), field.getJsonName().length()));
                printsBytes |= field.getType() == Descriptors.FieldDescriptor.Type.BYTES;
                wideNames |= isWide(field.getJsonName());
                if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
                    for (Descriptors.EnumValueDescriptor value : field.getEnumType().getValues()) {
                        wideNames |= isWide(value.getName());
                    }
                }
            }
            if (ANY.equals(type.getFullName())) {
                reachesAny = true;
            }
            for (Descriptors.FieldDescriptor field : type.getFields()) {
                if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
                    nests = true;
                    if (seen.add(field.getMessageType())) {
                        pending.add(field.getMessageType());
                    }
                } else if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM && !field.legacyEnumFieldTreatedAsClosed()) {
                    long unknownValue = unknownEnumValue(field.getEnumType());
                    openEnums.put(field.getEnumType(), unknownValue);
                    // a number of two bytes or more: alone, with its tag, or one of a list
                    perByte = Math.max(perByte, field.isRepeated()
                        ? (SMALL_VALUE + unknownValue + 1) / 2
                        : (FIELD_ENTRY + SMALL_VALUE + unknownValue + 2) / 3);
                } else if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
                    // the unknown field a message keeps for the numbers it declares no value for, once per field
                    closedEnumFields++;
                    closedEnumPerByte = Math.max(closedEnumPerByte, ((field.isRepeated() ? REPEATED_FIELD : FIELD_ENTRY) + UNKNOWN_FIELD + VALUE + 1) / 2);
                }
            }
        }
        if (nests) {
            // a nested message's tag and length: the field holding it, the message, and the map of its fields
            perByte = Math.max(perByte, (REPEATED_FIELD + maxWeight + FIELD_SET + 1) / 2);
            // each message can keep an unknown field for each closed enum field, charged to its first value
            perByte = Math.max(perByte, closedEnumPerByte);
        }
        // a byte of a field mask's paths or the largest bytes value, and the copy the printer makes of it
        if (printsStrings) {
            perByte = Math.max(perByte, PRINTED_STRING_PER_BYTE);
        } else if (printsBytes) {
            perByte = Math.max(perByte, PRINTED_BYTES_PER_BYTE);
        }
        long unknownEnumValues = 0;
        for (long unknownValue : openEnums.values()) {
            unknownEnumValues += unknownValue;
        }
        // a message that nests none is the only message, so each closed enum field keeps one unknown field at most
        long protobufBase = weight(root) + FIELD_SET + ONE_BYTE_NUMBERS * unknownEnumValues + (nests ? 0 : closedEnumFields * UNKNOWN_FIELD)
            + (printsStrings || printsBytes ? PRINTER_COPY_BASE : 0);
        long jsonBase = JSON_OBJECT + weight(root) + FIELD_SET + SHORT_JSON_NUMBERS * unknownEnumValues + READ_COPY_BASE;
        if (hasSpecialJson(root.getFullName())) {
            // a message whose JSON is not an object of its fields is charged its own form, whatever its length
            for (long[] form : forms(root)) {
                jsonBase = Math.max(jsonBase, JSON_OBJECT + FIELD_SET + SHORT_JSON_NUMBERS * unknownEnumValues + form[0]);
            }
        }
        return new Reach(root, perByte, protobufBase, jsonPerCharacter, jsonBase, reachesAny, longestNesting(root, 0, new HashMap<>()), longestEnumName, longestFieldName, wideNames);
    }

    private static boolean isWide(String name) {
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) > 0xFF) {
                return true;
            }
        }
        return false;
    }

    /**
     * How many levels of messages {@code type} can hold, inside each other; a type that can hold itself
     * nests as deep as protobuf allows.
     */
    private static int longestNesting(Descriptors.Descriptor type, int level, Map<Descriptors.Descriptor, Integer> longest) {
        Integer known = longest.get(type);
        if (known != null) {
            // a type still being measured holds itself
            return known < 0 ? GrpcConversionBudget.MAX_NESTING_DEPTH : known;
        }
        if (level >= GrpcConversionBudget.MAX_NESTING_DEPTH) {
            return GrpcConversionBudget.MAX_NESTING_DEPTH;
        }
        longest.put(type, -1);
        int deepest = 0;
        for (Descriptors.FieldDescriptor field : type.getFields()) {
            if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
                deepest = Math.max(deepest, Math.min(GrpcConversionBudget.MAX_NESTING_DEPTH, 1 + longestNesting(field.getMessageType(), level + 1, longest)));
            }
        }
        longest.put(type, deepest);
        return deepest;
    }

    private static final class Unchecked {
        private final GrpcConversionBudget budget;
        private final long largest;

        private Unchecked(GrpcConversionBudget budget, long largest) {
            this.budget = budget;
            this.largest = largest;
        }
    }

    static final class Reach {
        private final Descriptors.Descriptor root;
        private final long protobufPerByte;
        private final long protobufBase;
        private final long jsonPerCharacter;
        private final long jsonBase;
        private final boolean reachesAny;
        private final int maxDepth;
        private final int longestEnumName;
        private final int longestFieldName;
        private final boolean wideNames;
        private volatile Unchecked unchecked;

        private Reach(Descriptors.Descriptor root, long protobufPerByte, long protobufBase, long jsonPerCharacter, long jsonBase, boolean reachesAny, int maxDepth, int longestEnumName, int longestFieldName, boolean wideNames) {
            this.root = root;
            this.protobufPerByte = protobufPerByte;
            this.protobufBase = protobufBase;
            this.jsonPerCharacter = jsonPerCharacter;
            this.jsonBase = jsonBase;
            this.reachesAny = reachesAny;
            this.maxDepth = maxDepth;
            this.longestEnumName = longestEnumName;
            this.longestFieldName = longestFieldName;
            this.wideNames = wideNames;
        }
    }
}
