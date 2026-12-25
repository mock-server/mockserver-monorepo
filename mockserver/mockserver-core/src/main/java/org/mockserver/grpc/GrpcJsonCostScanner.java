package org.mockserver.grpc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.protobuf.Descriptors;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.TypeRegistry;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.Map;

import static org.mockserver.grpc.GrpcConversionCostModel.*;

/**
 * Reads the JSON of one message, without decoding it, and charges what protobuf's JSON parser would
 * allocate for it to a {@link GrpcConversionCharge}: its JSON tree, the message it builds, and for each
 * {@code google.protobuf.Any} the bytes its content is encoded to.
 * <p>
 * It reads with Gson's lenient reader, as protobuf's JSON parser does, so it accepts the same documents;
 * JSON that reader rejects ends the walk quietly and the parse that follows reports the same error it
 * always did.
 * <p>
 * The content of an {@code Any} whose {@code @type} comes first is read as it streams past. Any other
 * {@code Any} is read whole first, as protobuf's parser does, and the document read again that way.
 */
final class GrpcJsonCostScanner {

    private static final String TYPE_URL = "@type";
    private static final RuntimeException READ_WHOLE = new RuntimeException("an Any whose @type is not first", null, false, false) {
    };

    private final GrpcConversionCostModel model;
    private final TypeRegistry typeRegistry;
    private final GrpcConversionCharge charge;
    private final boolean streaming;
    // the estimated protobuf encoding of what has been read, for the re-encoding of each Any's content
    private long encoded;

    private GrpcJsonCostScanner(GrpcConversionCostModel model, TypeRegistry typeRegistry, GrpcConversionCharge charge, boolean streaming) {
        this.model = model;
        this.typeRegistry = typeRegistry;
        this.charge = charge;
        this.streaming = streaming;
    }

    static void scan(String json, Descriptors.Descriptor type, GrpcConversionCostModel model, TypeRegistry typeRegistry, GrpcConversionCharge charge) {
        GrpcConversionCharge streamed = charge.emptyCopy();
        try {
            new GrpcJsonCostScanner(model, typeRegistry, streamed, true).document(json, type, 0);
            charge.add(streamed.total());
        } catch (RuntimeException e) {
            if (e != READ_WHOLE) {
                throw e;
            }
            new GrpcJsonCostScanner(model, typeRegistry, charge, false).document(json, type, 0);
        }
    }

    private void document(String json, Descriptors.Descriptor type, int depth) {
        JsonReader reader = reader(json);
        try {
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) {
                message(reader, type, depth);
            }
        } catch (IOException e) {
            // not JSON protobuf can read: it reports its own error
        }
    }

    @SuppressWarnings("deprecation")
    private static JsonReader reader(String json) {
        JsonReader reader = new JsonReader(new StringReader(json));
        reader.setLenient(true);
        return reader;
    }

    private void message(JsonReader reader, Descriptors.Descriptor type, int depth) throws IOException {
        GrpcConversionCharge.checkDepth(depth);
        String fullName = type.getFullName();
        if (ANY.equals(fullName)) {
            any(reader, depth);
        } else if (SCALAR_JSON_TYPES.contains(fullName)) {
            // at most two fields, decoded from one primitive
            charge.add(weight(type) + FIELD_SET + 2 * FIELD_ENTRY + 2 * VALUE);
            primitive(reader);
        } else if (STRUCT.equals(fullName)) {
            charge.add(weight(type) + FIELD_SET + REPEATED_FIELD);
            Descriptors.FieldDescriptor fields = type.findFieldByName("fields");
            if (fields == null || !fields.isMapField()) {
                skip(reader);
            } else {
                mapField(reader, fields, depth);
            }
        } else if (LIST_VALUE.equals(fullName)) {
            charge.add(weight(type) + FIELD_SET + REPEATED_FIELD);
            Descriptors.FieldDescriptor values = type.findFieldByName("values");
            if (values == null || !values.isRepeated()) {
                skip(reader);
            } else {
                repeatedField(reader, values, depth);
            }
        } else if (VALUE_TYPE.equals(fullName)) {
            charge.add(weight(type) + FIELD_SET + FIELD_ENTRY);
            value(reader, type, depth);
        } else if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
            skip(reader);
        } else {
            charge.add(weight(type) + JSON_OBJECT);
            encoded += 2;
            reader.beginObject();
            members(reader, type, depth, null);
            reader.endObject();
        }
    }

    /**
     * The members of an object of {@code type}: each in the JSON tree, and each field it sets in the message,
     * with the map of fields the message keeps once it holds one.
     */
    private void members(JsonReader reader, Descriptors.Descriptor type, int depth, String stopAt) throws IOException {
        Map<String, Descriptors.FieldDescriptor> fields = model.jsonFieldNames(type);
        boolean holdsFields = false;
        while (reader.hasNext()) {
            String name = read(reader.nextName());
            if (name.equals(stopAt)) {
                // the parser keeps the last @type
                throw READ_WHOLE;
            }
            charge.add(JSON_MEMBER + 2L * name.length());
            Descriptors.FieldDescriptor field = fields.get(name);
            if (field == null) {
                skip(reader);
            } else {
                if (!holdsFields) {
                    charge.add(FIELD_SET);
                    holdsFields = true;
                }
                charge.add(field.isRepeated() ? REPEATED_FIELD : FIELD_ENTRY);
                field(reader, field, depth);
            }
        }
    }

    private void value(JsonReader reader, Descriptors.Descriptor valueType, int depth) throws IOException {
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                nestedMessage(reader, valueType, "struct_value", depth);
                break;
            case BEGIN_ARRAY:
                nestedMessage(reader, valueType, "list_value", depth);
                break;
            default:
                primitive(reader);
                break;
        }
    }

    private void nestedMessage(JsonReader reader, Descriptors.Descriptor parent, String fieldName, int depth) throws IOException {
        Descriptors.FieldDescriptor field = parent.findFieldByName(fieldName);
        if (field == null || field.getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            skip(reader);
        } else {
            message(reader, field.getMessageType(), depth + 1);
        }
    }

    private void field(JsonReader reader, Descriptors.FieldDescriptor field, int depth) throws IOException {
        if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
            reader.nextNull();
            charge.add(JSON_PRIMITIVE);
            if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE && VALUE_TYPE.equals(field.getMessageType().getFullName())) {
                charge.add(weight(field.getMessageType()) + FIELD_SET + FIELD_ENTRY + SMALL_VALUE);
            }
        } else if (field.isMapField()) {
            mapField(reader, field, depth);
        } else if (field.isRepeated()) {
            repeatedField(reader, field, depth);
        } else {
            single(reader, field, depth);
        }
    }

    private void mapField(JsonReader reader, Descriptors.FieldDescriptor field, int depth) throws IOException {
        Descriptors.Descriptor entry = field.getMessageType();
        Descriptors.FieldDescriptor valueField = entry.findFieldByName("value");
        Descriptors.FieldDescriptor keyField = entry.findFieldByName("key");
        if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT || valueField == null) {
            skip(reader);
            return;
        }
        boolean stringKeys = keyField != null && keyField.getJavaType() == Descriptors.FieldDescriptor.JavaType.STRING;
        charge.add(JSON_OBJECT);
        reader.beginObject();
        while (reader.hasNext()) {
            String key = read(reader.nextName());
            // the name in the tree, and an entry of two fields with its key
            charge.add(JSON_MEMBER + 2L * key.length() + weight(entry) + FIELD_SET + 2 * FIELD_ENTRY
                + (stringKeys ? LENGTH_DELIMITED + 2L * key.length() : VALUE));
            encoded += key.length() + 4;
            single(reader, valueField, depth);
        }
        reader.endObject();
    }

    private void repeatedField(JsonReader reader, Descriptors.FieldDescriptor field, int depth) throws IOException {
        if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_ARRAY) {
            skip(reader);
            return;
        }
        charge.add(JSON_ARRAY);
        reader.beginArray();
        while (reader.hasNext()) {
            single(reader, field, depth);
        }
        reader.endArray();
    }

    private void single(JsonReader reader, Descriptors.FieldDescriptor field, int depth) throws IOException {
        if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            message(reader, field.getMessageType(), depth + 1);
        } else if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.ENUM) {
            enumValue(reader, field.getEnumType());
        } else {
            primitive(reader);
        }
    }

    /**
     * An enum value is a name, or a number written as a number or a string; protobuf's parser creates a
     * value descriptor for a number an open enum declares no value for.
     */
    private void enumValue(JsonReader reader, Descriptors.EnumDescriptor type) throws IOException {
        String text;
        switch (reader.peek()) {
            case STRING:
                text = read(reader.nextString());
                charge.add(JSON_STRING + 2L * text.length() + SMALL_VALUE);
                encoded += 10;
                if (type.findValueByName(text) != null) {
                    return;
                }
                break;
            case NUMBER:
                text = read(reader.nextString());
                charge.add(JSON_NUMBER + text.length() + SMALL_VALUE);
                encoded += 10;
                break;
            default:
                primitive(reader);
                return;
        }
        if (!type.isClosed()) {
            Integer number = int32(text);
            if (number != null && type.findValueByNumber(number) == null) {
                charge.addUnknownEnumValue(type, number);
            }
        }
    }

    /**
     * The int32 protobuf's parser reads from {@code text}, or null if it reads none.
     */
    private static Integer int32(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            if (text.length() > 1000) {
                return null;
            }
            try {
                return new BigDecimal(text).intValueExact();
            } catch (NumberFormatException | ArithmeticException notAnInt) {
                return null;
            }
        }
    }

    /**
     * protobuf's parser reads an {@code Any} whole, to find its {@code @type}, and encodes its content to
     * bytes, so the content is read again here from its own text and its encoding charged.
     */
    private void any(JsonReader reader, int depth) throws IOException {
        // the Any, its two fields, and its type URL
        charge.add(MESSAGE + 2 * PER_DECLARED_FIELD + FIELD_SET + 2 * FIELD_ENTRY + LENGTH_DELIMITED);
        if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
            skip(reader);
            return;
        }
        if (streaming) {
            streamedAny(reader, depth);
            return;
        }
        JsonElement tree;
        try {
            tree = JsonParser.parseReader(reader);
        } catch (RuntimeException e) {
            throw new IOException(e);
        }
        if (!tree.isJsonObject()) {
            return;
        }
        JsonObject object = tree.getAsJsonObject();
        JsonElement typeUrl = object.get("@type");
        if (typeUrl == null || !typeUrl.isJsonPrimitive()) {
            // protobuf's parser rejects it, or it is the empty Any
            charge.add(JSON_OBJECT);
            return;
        }
        Descriptors.Descriptor contentType;
        try {
            contentType = typeRegistry.getDescriptorForTypeUrl(typeUrl.getAsString());
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            return;
        }
        if (contentType == null) {
            return;
        }
        GrpcConversionCharge.checkDepth(depth + 1);
        String contentText;
        charge.add(2L * typeUrl.getAsString().length());
        if (hasSpecialJson(contentType.getFullName())) {
            JsonElement value = object.get("value");
            contentText = value != null ? value.toString() : null;
            charge.add(JSON_OBJECT + 2 * JSON_MEMBER);
        } else {
            contentText = object.toString();
        }
        long encodedBefore = encoded;
        if (contentText != null) {
            charge.add(2L * contentText.length());
            document(contentText, contentType, depth + 1);
        }
        long contentEncoded = encoded - encodedBefore;
        charge.add(LENGTH_DELIMITED + contentEncoded);
        encoded += typeUrl.getAsString().length() + 4;
    }

    private void streamedAny(JsonReader reader, int depth) throws IOException {
        reader.beginObject();
        charge.add(JSON_OBJECT);
        if (!reader.hasNext()) {
            reader.endObject();
            return;
        }
        if (!TYPE_URL.equals(read(reader.nextName())) || reader.peek() != com.google.gson.stream.JsonToken.STRING) {
            throw READ_WHOLE;
        }
        String typeUrl = read(reader.nextString());
        // in the tree, and in the Any
        charge.add(JSON_MEMBER + 2L * TYPE_URL.length() + JSON_STRING + 4L * typeUrl.length());
        Descriptors.Descriptor contentType;
        try {
            contentType = typeRegistry.getDescriptorForTypeUrl(typeUrl);
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            contentType = null;
        }
        if (contentType == null) {
            // protobuf's parser rejects it
            while (reader.hasNext()) {
                charge.add(JSON_MEMBER + 2L * read(reader.nextName()).length());
                skip(reader);
            }
            reader.endObject();
            return;
        }
        GrpcConversionCharge.checkDepth(depth + 1);
        long encodedBefore = encoded;
        if (hasSpecialJson(contentType.getFullName())) {
            while (reader.hasNext()) {
                String name = read(reader.nextName());
                if (TYPE_URL.equals(name)) {
                    // the parser keeps the last @type
                    throw READ_WHOLE;
                }
                charge.add(JSON_MEMBER + 2L * name.length());
                if ("value".equals(name)) {
                    message(reader, contentType, depth + 1);
                } else {
                    skip(reader);
                }
            }
        } else {
            charge.add(weight(contentType));
            members(reader, contentType, depth + 1, TYPE_URL);
        }
        reader.endObject();
        charge.add(LENGTH_DELIMITED + encoded - encodedBefore);
        encoded += typeUrl.length() + 4;
    }

    /**
     * A string or name as read, charged the copy the reader makes of it, of which only the largest is kept.
     */
    private String read(String text) {
        charge.addReadString(text);
        return text;
    }

    private void primitive(JsonReader reader) throws IOException {
        switch (reader.peek()) {
            case STRING:
                // in the tree, and in the message, either as text or as the bytes it encodes
                int length = read(reader.nextString()).length();
                charge.add(JSON_STRING + LENGTH_DELIMITED + 2 * GrpcConversionBudget.heapTaken(2L * length));
                encoded += length + 2;
                break;
            case NUMBER:
                charge.add(JSON_NUMBER + read(reader.nextString()).length() + VALUE);
                encoded += 10;
                break;
            case BOOLEAN:
                reader.nextBoolean();
                charge.add(JSON_PRIMITIVE + SMALL_VALUE);
                encoded += 2;
                break;
            case NULL:
                reader.nextNull();
                charge.add(JSON_PRIMITIVE);
                break;
            default:
                skip(reader);
                break;
        }
    }

    /**
     * Reads past one value, charging the JSON tree protobuf's parser builds for it.
     */
    private void skip(JsonReader reader) throws IOException {
        int depth = 0;
        do {
            switch (reader.peek()) {
                case BEGIN_OBJECT:
                    reader.beginObject();
                    charge.add(JSON_OBJECT);
                    depth++;
                    break;
                case END_OBJECT:
                    reader.endObject();
                    depth--;
                    break;
                case BEGIN_ARRAY:
                    reader.beginArray();
                    charge.add(JSON_ARRAY);
                    depth++;
                    break;
                case END_ARRAY:
                    reader.endArray();
                    depth--;
                    break;
                case NAME:
                    charge.add(JSON_MEMBER + 2L * read(reader.nextName()).length());
                    break;
                case STRING:
                    charge.add(JSON_STRING + 2L * read(reader.nextString()).length());
                    break;
                case NUMBER:
                    charge.add(JSON_NUMBER + read(reader.nextString()).length());
                    break;
                case BOOLEAN:
                    reader.nextBoolean();
                    charge.add(JSON_PRIMITIVE);
                    break;
                case NULL:
                    reader.nextNull();
                    charge.add(JSON_PRIMITIVE);
                    break;
                default:
                    return;
            }
        } while (depth > 0);
    }
}
