package org.mockserver.grpc;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.openapi.examples.GenerationOptions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Synthesizes schema-valid example protobuf messages from a loaded protobuf
 * {@link Descriptors.Descriptor}. This is the gRPC analogue of the GraphQL
 * {@code GraphQLResponseSynthesizer} and the OpenAPI {@code ExampleBuilder}: given a
 * message type from a descriptor loaded via {@code PUT /mockserver/grpc/descriptors}, it
 * walks the message's fields and emits a deterministic, type-correct placeholder value for
 * every field — no hand-authored response body required.
 *
 * <p>The synthesizer builds a real {@link DynamicMessage} rather than hand-rolling JSON, so
 * the result is guaranteed to be a valid instance of the message type and round-trips
 * cleanly through {@link GrpcJsonMessageConverter} (well-known types such as
 * {@code google.protobuf.Timestamp} are rendered by the standard protobuf-JSON printer when
 * the type registry knows them).
 *
 * <p>Synthesis rules:
 * <ul>
 *   <li>scalars produce deterministic placeholders by Java/proto type
 *       (string {@code "string"}, numbers {@code 0}/{@code 0.0}, bool {@code true},
 *       bytes empty)</li>
 *   <li>enums produce their first declared value (index 0)</li>
 *   <li>nested messages recurse into a synthesized sub-message</li>
 *   <li>repeated fields produce a single synthesized element</li>
 *   <li>map fields produce a single synthesized entry; a map whose entry type has more than a
 *       key and a value, or a field of a map entry type outside a map, is left empty</li>
 *   <li>well-known message types ({@code Timestamp}, {@code Duration}, the scalar wrappers,
 *       {@code Struct}/{@code Value}/{@code Empty}) get sensible canonical values</li>
 *   <li>recursion is bounded; a message type already on the current path is left at its
 *       proto default to avoid infinite recursion on self-referential schemas</li>
 *   <li>each synthesis runs within the shared example {@link GenerationBudget}; a synthesis
 *       over it fails with a {@link GrpcException}</li>
 * </ul>
 *
 * <p>Instances are stateless and thread-safe.
 */
public class GrpcExampleSynthesizer {

    private static final int MAX_RECURSION_DEPTH = 25;
    private static final String STRING_PLACEHOLDER = "string";

    /**
     * Synthesize a schema-valid example message for the supplied message descriptor and
     * render it as protobuf-JSON via the supplied converter.
     *
     * @param messageDescriptor the message type to synthesize (e.g. a method's output type)
     * @param converter         the converter used to render the message as protobuf-JSON
     * @return a protobuf-JSON string that is a valid instance of {@code messageDescriptor}
     * @throws GrpcException if synthesis or rendering fails or exceeds the {@link GenerationBudget}
     */
    public String synthesizeJson(Descriptors.Descriptor messageDescriptor, GrpcJsonMessageConverter converter) {
        if (messageDescriptor == null) {
            throw new GrpcException("cannot synthesize gRPC example for a null message descriptor");
        }
        if (converter == null) {
            throw new GrpcException("cannot synthesize gRPC example without a message converter");
        }
        Run run = new Run();
        DynamicMessage message = synthesize(messageDescriptor, run);
        try {
            return converter.toJson(message.toByteArray(), messageDescriptor, run.budget.getMaxSerialisedCharacters());
        } catch (GeneratedExampleTooLargeException e) {
            throw tooLarge(messageDescriptor, e);
        }
    }

    /**
     * Synthesize a schema-valid example {@link DynamicMessage} for the supplied message
     * descriptor.
     */
    public DynamicMessage synthesizeMessage(Descriptors.Descriptor messageDescriptor) {
        if (messageDescriptor == null) {
            throw new GrpcException("cannot synthesize gRPC example for a null message descriptor");
        }
        return synthesize(messageDescriptor, new Run());
    }

    private DynamicMessage synthesize(Descriptors.Descriptor messageDescriptor, Run run) {
        try {
            return buildMessage(messageDescriptor, 0, run);
        } catch (GeneratedExampleTooLargeException e) {
            throw tooLarge(messageDescriptor, e);
        }
    }

    private static GrpcException tooLarge(Descriptors.Descriptor messageDescriptor, GeneratedExampleTooLargeException e) {
        return new GrpcException("cannot synthesize gRPC example for " + messageDescriptor.getFullName() + ", " + e.getMessage(), e, GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
    }

    private static final class Run {
        private final GenerationBudget budget = GenerationOptions.forRun(null).getBudget();
        private final Set<String> path = new HashSet<>();
        private final Map<Descriptors.Descriptor, List<Descriptors.FieldDescriptor>> fieldsToPopulate = new HashMap<>();

        private List<Descriptors.FieldDescriptor> fieldsToPopulate(Descriptors.Descriptor descriptor) {
            return fieldsToPopulate.computeIfAbsent(descriptor, GrpcExampleSynthesizer::fieldsToPopulate);
        }
    }

    // only the first field of each oneof, so the example is valid
    private static List<Descriptors.FieldDescriptor> fieldsToPopulate(Descriptors.Descriptor descriptor) {
        List<Descriptors.FieldDescriptor> fields = new ArrayList<>();
        Set<Descriptors.OneofDescriptor> populatedOneofs = new HashSet<>();
        for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
            Descriptors.OneofDescriptor oneof = field.getContainingOneof();
            if (oneof == null || populatedOneofs.add(oneof)) {
                fields.add(field);
            }
        }
        return fields;
    }

    // protobuf sizes and walks every instance, even an empty one, by its type's fields and oneofs
    private static long instanceCost(Descriptors.Descriptor type) {
        return 1L + type.getFields().size() + type.getOneofs().size();
    }

    private DynamicMessage buildMessage(Descriptors.Descriptor descriptor, int depth, Run run) {
        run.budget.countNodes(instanceCost(descriptor));
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor);
        if (depth > MAX_RECURSION_DEPTH) {
            return builder.build();
        }

        // a type on the path is never built again, so removing it below restores the parent's path
        run.path.add(descriptor.getFullName());

        for (Descriptors.FieldDescriptor field : run.fieldsToPopulate(descriptor)) {
            run.budget.countCharacters(field.getJsonName().length());

            if (field.isMapField()) {
                Object entry = buildMapEntry(field, depth, run);
                if (entry != null) {
                    builder.addRepeatedField(field, entry);
                }
                continue;
            }

            if (field.isRepeated()) {
                Object element = buildFieldValue(field, depth, run);
                if (element != null) {
                    builder.addRepeatedField(field, element);
                }
                continue;
            }

            Object value = buildFieldValue(field, depth, run);
            if (value != null) {
                builder.setField(field, value);
            }
        }

        run.path.remove(descriptor.getFullName());
        return builder.build();
    }

    private Object buildMapEntry(Descriptors.FieldDescriptor mapField, int depth, Run run) {
        run.budget.countNodes(instanceCost(mapField.getMessageType()));
        Descriptors.Descriptor entryType = mapField.getMessageType();
        Descriptors.FieldDescriptor keyField = entryType.findFieldByName("key");
        Descriptors.FieldDescriptor valueField = entryType.findFieldByName("value");
        if (keyField == null || valueField == null || !isPlainMapEntry(entryType)) {
            return null;
        }
        DynamicMessage.Builder entryBuilder = DynamicMessage.newBuilder(entryType);
        Object key = buildFieldValue(keyField, depth, run);
        Object value = buildFieldValue(valueField, depth, run);
        if (key != null) {
            entryBuilder.setField(keyField, key);
        }
        if (value != null) {
            entryBuilder.setField(valueField, value);
        }
        return entryBuilder.build();
    }

    // protobuf fills in every field of a map entry left unset, so only build an entry whose key and value are set here
    private static boolean isPlainMapEntry(Descriptors.Descriptor entryType) {
        if (entryType.getFields().size() != 2) {
            return false;
        }
        for (Descriptors.FieldDescriptor field : entryType.getFields()) {
            if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE && isMapEntry(field.getMessageType())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isMapEntry(Descriptors.Descriptor type) {
        return type.getOptions().getMapEntry();
    }

    private Object buildFieldValue(Descriptors.FieldDescriptor field, int depth, Run run) {
        if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
            return buildMessageField(field.getMessageType(), depth, run);
        }
        run.budget.countNode();
        switch (field.getJavaType()) {
            case INT:
                return 0;
            case LONG:
                return 0L;
            case FLOAT:
                return 0.0f;
            case DOUBLE:
                return 0.0d;
            case BOOLEAN:
                return true;
            case STRING:
                run.budget.countCharacters(STRING_PLACEHOLDER.length());
                return STRING_PLACEHOLDER;
            case BYTE_STRING:
                return ByteString.EMPTY;
            case ENUM:
                return firstEnumValue(field.getEnumType(), run);
            default:
                return null;
        }
    }

    private Descriptors.EnumValueDescriptor firstEnumValue(Descriptors.EnumDescriptor enumType, Run run) {
        if (enumType.getValues().isEmpty()) {
            return null;
        }
        Descriptors.EnumValueDescriptor value = enumType.getValues().get(0);
        run.budget.countCharacters(value.getName().length());
        return value;
    }

    private Object buildMessageField(Descriptors.Descriptor messageType, int depth, Run run) {
        if (isMapEntry(messageType)) {
            return null;
        }
        Object wellKnown = wellKnownValue(messageType);
        if (wellKnown != null) {
            run.budget.countNodes(instanceCost(messageType));
            return wellKnown;
        }
        // guard against infinite recursion on self-referential schemas: leave the field
        // at its proto default (an empty sub-message) rather than recursing forever
        if (run.path.contains(messageType.getFullName())) {
            run.budget.countNodes(instanceCost(messageType));
            return DynamicMessage.getDefaultInstance(messageType);
        }
        return buildMessage(messageType, depth + 1, run);
    }

    /**
     * Provides canonical example values for the protobuf well-known types so the synthesized
     * JSON renders the way the standard protobuf-JSON printer expects (e.g. a Timestamp as an
     * RFC-3339 string rather than {@code {seconds, nanos}}). Returns {@code null} for any type
     * that is not a recognised well-known type, in which case the normal recursion applies.
     */
    private Object wellKnownValue(Descriptors.Descriptor messageType) {
        String fullName = messageType.getFullName();
        switch (fullName) {
            case "google.protobuf.Timestamp": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "seconds", 1577836800L); // 2020-01-01T00:00:00Z
                return b.build();
            }
            case "google.protobuf.Duration": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "seconds", 0L);
                return b.build();
            }
            case "google.protobuf.StringValue": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", "string");
                return b.build();
            }
            case "google.protobuf.BoolValue": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", true);
                return b.build();
            }
            case "google.protobuf.Int32Value":
            case "google.protobuf.UInt32Value": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", 0);
                return b.build();
            }
            case "google.protobuf.Int64Value":
            case "google.protobuf.UInt64Value": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", 0L);
                return b.build();
            }
            case "google.protobuf.FloatValue": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", 0.0f);
                return b.build();
            }
            case "google.protobuf.DoubleValue": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", 0.0d);
                return b.build();
            }
            case "google.protobuf.BytesValue": {
                DynamicMessage.Builder b = DynamicMessage.newBuilder(messageType);
                setIfPresent(b, messageType, "value", ByteString.EMPTY);
                return b.build();
            }
            case "google.protobuf.Empty":
            case "google.protobuf.Struct":
            case "google.protobuf.Value":
            case "google.protobuf.Any":
                // an empty instance renders cleanly as {} / null and avoids over-specifying
                return DynamicMessage.getDefaultInstance(messageType);
            default:
                return null;
        }
    }

    private void setIfPresent(DynamicMessage.Builder builder, Descriptors.Descriptor type, String fieldName, Object value) {
        Descriptors.FieldDescriptor field = type.findFieldByName(fieldName);
        if (field != null) {
            builder.setField(field, value);
        }
    }
}
