package org.mockserver.grpc;

import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.TypeRegistry;
import com.google.protobuf.util.JsonFormat;
import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;

/**
 * The estimates the conversion budget is enforced against are at least the heap a decoded message retains, for
 * each common shape of element: from protobuf, the message; from JSON, the JSON tree and the message, as both
 * are held at the parse's peak. Measures retained heap, so it runs in the sequential phase.
 */
public class GrpcConversionCostCalibrationTest {

    private static final int ELEMENTS = 20_000;
    private static Object kept;

    @Test
    public void shouldEstimateAtLeastTheHeapEachShapeRetains() throws Exception {
        Assume.assumeTrue("System.gc() does not collect", gcCollects());
        List<String> underestimated = new ArrayList<>();
        measure("map<string,string>", (type, message) -> {
            Descriptors.FieldDescriptor field = type.findFieldByName("ss");
            Descriptors.Descriptor entry = field.getMessageType();
            for (int i = 0; i < ELEMENTS; i++) {
                message.addRepeatedField(field, DynamicMessage.newBuilder(entry)
                    .setField(entry.findFieldByName("key"), Integer.toString(i, 36))
                    .setField(entry.findFieldByName("value"), "v").build());
            }
        }, underestimated);
        measure("repeated short string", (type, message) -> repeat(type, message, "s", i -> "a"), underestimated);
        measure("repeated short bytes", (type, message) -> repeat(type, message, "b", i -> ByteString.copyFrom(new byte[]{(byte) i})), underestimated);
        measure("nested message with one field", (type, message) -> {
            Descriptors.FieldDescriptor field = type.findFieldByName("k");
            Descriptors.Descriptor nested = field.getMessageType();
            for (int i = 0; i < ELEMENTS; i++) {
                message.addRepeatedField(field, DynamicMessage.newBuilder(nested).setField(nested.findFieldByName("x"), 1000 + i).build());
            }
        }, underestimated);
        measure("packed int64 of two bytes", (type, message) -> repeat(type, message, "l", i -> 200L + i % 16000), underestimated);
        measure("packed double", (type, message) -> repeat(type, message, "d", i -> i + 0.5), underestimated);
        measure("packed int32 of two bytes", (type, message) -> repeat(type, message, "i", i -> 200 + i % 16000), underestimated);
        measure("open enum numbers it declares no value for", (type, message) -> {
            Descriptors.FieldDescriptor field = type.findFieldByName("e");
            for (int i = 0; i < ELEMENTS; i++) {
                message.addRepeatedField(field, field.getEnumType().findValueByNumberCreatingIfUnknown(2 + i));
            }
        }, underestimated);

        assertThat(underestimated, empty());
    }

    private interface Element {
        Object at(int i);
    }

    private static void repeat(Descriptors.Descriptor type, DynamicMessage.Builder message, String name, Element element) {
        Descriptors.FieldDescriptor field = type.findFieldByName(name);
        for (int i = 0; i < ELEMENTS; i++) {
            message.addRepeatedField(field, element.at(i));
        }
    }

    private static void measure(String shape, BiConsumer<Descriptors.Descriptor, DynamicMessage.Builder> fill, List<String> underestimated) throws Exception {
        Descriptors.Descriptor source = type();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(source);
        fill.accept(source, builder);
        DynamicMessage message = builder.build();
        byte[] bytes = message.toByteArray();
        String json = JsonFormat.printer().omittingInsignificantWhitespace().print(message);
        message = null;
        builder = null;

        Descriptors.Descriptor estimated = type();
        GrpcJsonMessageConverter converter = new GrpcJsonMessageConverter(TypeRegistry.newBuilder().add(estimated).build());
        long protobufEstimate = converter.decodedSizeEstimate(bytes, estimated);
        long jsonEstimate = converter.jsonDecodedSizeEstimate(json, estimated);

        // each measurement decodes with descriptors of its own, so no value descriptor is shared with another,
        // after decoding once with them, so what a descriptor builds on first use is not counted
        long decoded = Long.MAX_VALUE;
        long tree = Long.MAX_VALUE;
        long parsed = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 6 && (attempt < 2 || decoded == Long.MAX_VALUE || tree == Long.MAX_VALUE || parsed == Long.MAX_VALUE); attempt++) {
            Descriptors.Descriptor wire = type();
            Decode fromProtobuf = () -> DynamicMessage.parseFrom(wire, bytes);
            fromProtobuf.decode();
            decoded = smallestMeasured(decoded, retained(fromProtobuf));
            tree = smallestMeasured(tree, retained(() -> JsonParser.parseString(json)));
            Descriptors.Descriptor fromJson = type();
            Decode fromJsonText = () -> {
                DynamicMessage.Builder target = DynamicMessage.newBuilder(fromJson);
                JsonFormat.parser().merge(json, target);
                return target.build();
            };
            fromJsonText.decode();
            parsed = smallestMeasured(parsed, retained(fromJsonText));
        }
        // a heap that shrank while it was measured was disturbed by something else, which says nothing
        Assume.assumeTrue("the heap was disturbed while it was measured", decoded != Long.MAX_VALUE && tree != Long.MAX_VALUE && parsed != Long.MAX_VALUE);
        check(shape + " from protobuf", decoded, protobufEstimate, underestimated);
        check(shape + " from JSON", tree + parsed, jsonEstimate, underestimated);
    }

    private static long smallestMeasured(long smallest, long retained) {
        return retained > 0 ? Math.min(smallest, retained) : smallest;
    }

    private static void check(String shape, long retained, long estimate, List<String> underestimated) {
        if (retained <= 0 || retained > estimate) {
            underestimated.add(String.format("%s retained %d bytes for an estimate of %d (%.2f)", shape, retained, estimate, (double) retained / estimate));
        }
    }

    private interface Decode {
        Object decode() throws Exception;
    }

    private static long retained(Decode decode) throws Exception {
        kept = null;
        long before = usedAfterGc();
        kept = decode.decode();
        long after = usedAfterGc();
        kept = null;
        return after - before;
    }

    private static boolean gcCollects() throws Exception {
        long before = usedAfterGc();
        kept = new byte[16 * 1024 * 1024];
        long held = usedAfterGc() - before;
        kept = null;
        long released = usedAfterGc() - before;
        return held > 15 * 1024 * 1024 && released < 1024 * 1024;
    }

    private static long usedAfterGc() throws InterruptedException {
        for (int i = 0; i < 4; i++) {
            System.gc();
            Thread.sleep(10);
        }
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    /**
     * A fresh copy of the message type every shape is a field of.
     */
    private static Descriptors.Descriptor type() throws Descriptors.DescriptorValidationException {
        DescriptorProto entry = DescriptorProto.newBuilder().setName("SsEntry")
            .setOptions(MessageOptions.newBuilder().setMapEntry(true))
            .addField(field("key", 1, TYPE_STRING, LABEL_OPTIONAL, null))
            .addField(field("value", 2, TYPE_STRING, LABEL_OPTIONAL, null))
            .build();
        DescriptorProto shapes = DescriptorProto.newBuilder().setName("Shapes")
            .addNestedType(entry)
            .addField(field("ss", 1, TYPE_MESSAGE, LABEL_REPEATED, ".calibration.Shapes.SsEntry"))
            .addField(field("s", 2, TYPE_STRING, LABEL_REPEATED, null))
            .addField(field("b", 3, TYPE_BYTES, LABEL_REPEATED, null))
            .addField(field("k", 4, TYPE_MESSAGE, LABEL_REPEATED, ".calibration.Nested"))
            .addField(field("l", 5, TYPE_INT64, LABEL_REPEATED, null))
            .addField(field("d", 6, TYPE_DOUBLE, LABEL_REPEATED, null))
            .addField(field("i", 7, TYPE_INT32, LABEL_REPEATED, null))
            .addField(field("e", 8, TYPE_ENUM, LABEL_REPEATED, ".calibration.ModeOfOperationWithAnUnusuallyLongName"))
            .build();
        FileDescriptorProto file = FileDescriptorProto.newBuilder().setName("calibration.proto").setPackage("calibration").setSyntax("proto3")
            .addMessageType(DescriptorProto.newBuilder().setName("Nested").addField(field("x", 1, TYPE_INT32, LABEL_OPTIONAL, null)))
            .addMessageType(shapes)
            .addEnumType(EnumDescriptorProto.newBuilder().setName("ModeOfOperationWithAnUnusuallyLongName")
                .addValue(EnumValueDescriptorProto.newBuilder().setName("MODE_UNSPECIFIED").setNumber(0))
                .addValue(EnumValueDescriptorProto.newBuilder().setName("MODE_ON").setNumber(1)))
            .build();
        return Descriptors.FileDescriptor.buildFrom(file, new Descriptors.FileDescriptor[0]).findMessageTypeByName("Shapes");
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type, FieldDescriptorProto.Label label, String typeName) {
        FieldDescriptorProto.Builder field = FieldDescriptorProto.newBuilder().setName(name).setNumber(number).setType(type).setLabel(label);
        if (typeName != null) {
            field.setTypeName(typeName);
        }
        return field.build();
    }
}
