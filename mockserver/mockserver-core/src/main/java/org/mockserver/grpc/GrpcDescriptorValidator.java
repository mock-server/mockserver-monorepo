package org.mockserver.grpc;

import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.Descriptors;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Set;

/**
 * Checks descriptors once, when they are loaded, against rules protobuf-java does not enforce itself, so a descriptor
 * set that {@code protoc} would not produce is refused before any message is built from it:
 * <ul>
 * <li>a {@code map_entry} message type has exactly a {@code key} field (number 1) of an integral, {@code bool} or
 * {@code string} type and a {@code value} field (number 2) that is not a group, both singular, and no other fields,
 * oneofs, extensions, extension ranges, nested messages or nested enums;</li>
 * <li>a {@code map_entry} type is used only as the element type of the repeated map field {@code protoc} generates for
 * it: declared in the same message, named after the entry, and not an extension;</li>
 * <li>every oneof has at least one field;</li>
 * <li>a message type has at most {@link #MAX_FIELDS_PER_MESSAGE} fields, proto3 {@code optional} fields included, and
 * {@link #MAX_ONEOFS_PER_MESSAGE} {@code oneof} declarations, not counting the synthetic oneof of each proto3
 * {@code optional} field (each holds one field, so the field limit bounds them);</li>
 * <li>a file's chain of imports is at most {@link #MAX_IMPORT_DEPTH} files long.</li>
 * </ul>
 */
public final class GrpcDescriptorValidator {

    /**
     * The most fields, proto3 {@code optional} fields included, one message type may declare.
     */
    public static final int MAX_FIELDS_PER_MESSAGE = 4096;
    /**
     * The most {@code oneof} declarations one message type may declare, not counting the synthetic oneofs of proto3
     * {@code optional} fields.
     */
    public static final int MAX_ONEOFS_PER_MESSAGE = 1024;
    /**
     * The longest chain of imports, counting the importing file, a loaded file may have.
     */
    public static final int MAX_IMPORT_DEPTH = 512;

    private static final Set<FieldDescriptorProto.Type> MAP_KEY_TYPES = EnumSet.of(
        FieldDescriptorProto.Type.TYPE_INT32, FieldDescriptorProto.Type.TYPE_INT64,
        FieldDescriptorProto.Type.TYPE_UINT32, FieldDescriptorProto.Type.TYPE_UINT64,
        FieldDescriptorProto.Type.TYPE_SINT32, FieldDescriptorProto.Type.TYPE_SINT64,
        FieldDescriptorProto.Type.TYPE_FIXED32, FieldDescriptorProto.Type.TYPE_FIXED64,
        FieldDescriptorProto.Type.TYPE_SFIXED32, FieldDescriptorProto.Type.TYPE_SFIXED64,
        FieldDescriptorProto.Type.TYPE_BOOL, FieldDescriptorProto.Type.TYPE_STRING
    );

    private GrpcDescriptorValidator() {
    }

    /**
     * Validates every message type and extension the files declare.
     *
     * @throws GrpcDescriptorValidationException naming the first type and rule broken
     */
    public static void validate(Collection<Descriptors.FileDescriptor> files) {
        for (Descriptors.FileDescriptor file : files) {
            for (Descriptors.FieldDescriptor extension : file.getExtensions()) {
                validateFieldType(extension);
            }
            Deque<Descriptors.Descriptor> pending = new ArrayDeque<>(file.getMessageTypes());
            while (!pending.isEmpty()) {
                Descriptors.Descriptor message = pending.pop();
                validateMessage(message);
                pending.addAll(message.getNestedTypes());
            }
        }
    }

    private static void validateMessage(Descriptors.Descriptor message) {
        if (message.getFields().size() > MAX_FIELDS_PER_MESSAGE) {
            throw invalid(message, "declares " + message.getFields().size() + " fields, proto3 optional fields included, more than the "
                + MAX_FIELDS_PER_MESSAGE + " allowed per message type");
        }
        if (message.getRealOneofs().size() > MAX_ONEOFS_PER_MESSAGE) {
            throw invalid(message, "declares " + message.getRealOneofs().size() + " oneofs, more than the " + MAX_ONEOFS_PER_MESSAGE
                + " allowed per message type (proto3 optional fields are not counted as oneofs)");
        }
        for (Descriptors.OneofDescriptor oneof : message.getOneofs()) {
            if (oneof.getFieldCount() == 0) {
                throw invalid(message, "declares oneof '" + oneof.getName() + "' with no fields; every oneof must have at least one field");
            }
        }
        if (message.getOptions().getMapEntry()) {
            validateMapEntry(message);
        }
        for (Descriptors.FieldDescriptor field : message.getFields()) {
            validateFieldType(field);
        }
        for (Descriptors.FieldDescriptor extension : message.getExtensions()) {
            validateFieldType(extension);
        }
    }

    private static void validateMapEntry(Descriptors.Descriptor entry) {
        if (entry.getFields().size() != 2
            || !entry.getOneofs().isEmpty()
            || !entry.getExtensions().isEmpty()
            || entry.toProto().getExtensionRangeCount() != 0
            || !entry.getNestedTypes().isEmpty()
            || !entry.getEnumTypes().isEmpty()) {
            throw invalid(entry, "is marked map_entry but does not have exactly a key and a value field and nothing else; a map entry may not declare other fields, oneofs, extensions, extension ranges or nested types");
        }
        FieldDescriptorProto key = entry.getFields().get(0).toProto();
        FieldDescriptorProto value = entry.getFields().get(1).toProto();
        if (key.getNumber() != 1 || !"key".equals(key.getName()) || key.getLabel() != FieldDescriptorProto.Label.LABEL_OPTIONAL) {
            throw invalid(entry, "is marked map_entry but its first field is not a singular field named 'key' with number 1");
        }
        if (!MAP_KEY_TYPES.contains(key.getType())) {
            throw invalid(entry, "is marked map_entry but its key field is " + key.getType() + "; a map key must be an integral, bool or string type");
        }
        if (value.getNumber() != 2 || !"value".equals(value.getName()) || value.getLabel() != FieldDescriptorProto.Label.LABEL_OPTIONAL) {
            throw invalid(entry, "is marked map_entry but its second field is not a singular field named 'value' with number 2");
        }
        if (value.getType() == FieldDescriptorProto.Type.TYPE_GROUP) {
            throw invalid(entry, "is marked map_entry but its value field is a group");
        }
    }

    private static void validateFieldType(Descriptors.FieldDescriptor field) {
        if (field.getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            return;
        }
        Descriptors.Descriptor entry = field.getMessageType();
        if (!entry.getOptions().getMapEntry()) {
            return;
        }
        FieldDescriptorProto proto = field.toProto();
        boolean generatedMapField = !field.isExtension()
            && proto.getLabel() == FieldDescriptorProto.Label.LABEL_REPEATED
            && proto.getType() == FieldDescriptorProto.Type.TYPE_MESSAGE
            && entry.getContainingType() == field.getContainingType()
            && entry.getName().equals(mapEntryName(field.getName()));
        if (!generatedMapField) {
            throw new GrpcDescriptorValidationException("invalid gRPC descriptor: field '" + field.getFullName() + "' uses map_entry message type '" + entry.getFullName()
                + "' but is not the repeated map field declared for it; a map_entry type may only be the element type of its own map field");
        }
    }

    /**
     * The entry type name {@code protoc} generates for a map field: the field name in upper camel case plus
     * {@code Entry}.
     */
    static String mapEntryName(String fieldName) {
        StringBuilder name = new StringBuilder(fieldName.length() + 5);
        boolean capitalizeNext = true;
        for (int i = 0; i < fieldName.length(); i++) {
            char character = fieldName.charAt(i);
            if (character == '_') {
                capitalizeNext = true;
            } else if (capitalizeNext) {
                name.append(character >= 'a' && character <= 'z' ? (char) (character - ('a' - 'A')) : character);
                capitalizeNext = false;
            } else {
                name.append(character);
            }
        }
        return name.append("Entry").toString();
    }

    private static GrpcDescriptorValidationException invalid(Descriptors.Descriptor message, String rule) {
        return new GrpcDescriptorValidationException("invalid gRPC descriptor: message type '" + message.getFullName() + "' " + rule);
    }
}
