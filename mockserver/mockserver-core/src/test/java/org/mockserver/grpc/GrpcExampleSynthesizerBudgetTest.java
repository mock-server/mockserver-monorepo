package org.mockserver.grpc;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.Descriptors;
import com.google.protobuf.TypeRegistry;
import com.google.protobuf.WrappersProto;
import org.junit.Test;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.testing.AllocationMeasurement;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;

/**
 * A small descriptor whose message types each reference the next type several times describes an
 * example that doubles in size with every level. Synthesis must stop at the {@link GenerationBudget}
 * limits, in time and memory proportional to the budget, rather than build the whole example.
 */
public class GrpcExampleSynthesizerBudgetTest {

    private static final int LEVELS = 25;
    // within the value budget counted one per message, but MANY^2 oneof slots if each message were charged one
    private static final int MANY = 20_000;
    private static final int MAPS = 2_000;
    private static final String CHARACTER_LIMIT = "it exceeds the limit of " + GenerationBudget.DEFAULT_MAX_CHARACTERS + " characters";
    private static final long MAX_ALLOCATED_BYTES = 128L * 1024 * 1024;
    private static final long MAX_MILLIS = TimeUnit.SECONDS.toMillis(20);

    private final GrpcExampleSynthesizer synthesizer = new GrpcExampleSynthesizer();

    private enum Reference {
        SINGULAR, REPEATED, MAP
    }

    @Test
    public void shouldStopSynthesizingWhenSingularFieldsMultiplyPastTheBudget() {
        assertBounded(fanOut(LEVELS, Reference.SINGULAR));
    }

    @Test
    public void shouldStopSynthesizingWhenRepeatedFieldsMultiplyPastTheBudget() {
        assertBounded(fanOut(LEVELS, Reference.REPEATED));
    }

    @Test
    public void shouldStopSynthesizingWhenMapFieldsMultiplyPastTheBudget() {
        assertBounded(fanOut(LEVELS, Reference.MAP));
    }

    @Test
    public void shouldChargeEachDefaultLeftByTheRecursionGuardForItsWholeType() {
        assertBounded(manyOneofsBehindTheRecursionGuard(), "t.X");
    }

    @Test
    public void shouldChargeEachEmptyMessageLeftAtTheDepthLimitForItsWholeType() {
        assertBounded(manyOneofsBeyondTheDepthLimit(), "t.M0");
    }

    @Test
    public void shouldStopWhenTheJsonPassesItsLimitWithinTheValueAndCharacterBudget() {
        assertBounded(wideMessageAtTheDepthLimit(), "t.M0", "serialised form exceeds the limit of 4000000 characters");
    }

    @Test
    public void shouldChargeFieldNames() {
        // 1,000 names of 1,001 characters pass the character budget with only 2,001 values
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 1_000; number++) {
            x.addField(field(String.format("f%04d", number) + "a".repeat(996), number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_BOOL, null));
        }
        assertBounded(build(FileDescriptorProto.newBuilder().addMessageType(x), "X"), "t.X", CHARACTER_LIMIT);
    }

    @Test
    public void shouldChargeStringValues() {
        // the 22-character names alone come to 880,000 characters; the 6-character values push it over
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 40_000; number++) {
            x.addField(field(String.format("s%021d", number), number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null));
        }
        assertBounded(build(FileDescriptorProto.newBuilder().addMessageType(x), "X"), "t.X", CHARACTER_LIMIT);
    }

    @Test
    public void shouldChargeEachMessageForOneofsWithoutFields() {
        DescriptorProto.Builder y = DescriptorProto.newBuilder().setName("Y");
        for (int index = 0; index < MANY; index++) {
            y.addOneofDecl(OneofDescriptorProto.newBuilder().setName("o" + index));
        }
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 10; number++) {
            x.addField(field("y" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.Y"));
        }
        assertBounded(build(FileDescriptorProto.newBuilder().addMessageType(y).addMessageType(x), "X"), "t.X");
    }

    @Test
    public void shouldChargeEnumValueNames() {
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder().setSyntax("proto2")
            .addEnumType(EnumDescriptorProto.newBuilder().setName("E")
                .addValue(EnumValueDescriptorProto.newBuilder().setName("V" + "A".repeat(1_000_000)).setNumber(1)))
            .addMessageType(DescriptorProto.newBuilder().setName("X")
                .addField(field("e", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_ENUM, ".t.E")));
        assertBounded(build(file, "X"), "t.X", CHARACTER_LIMIT);
    }

    @Test
    public void shouldChargeEachMapEntryForItsType() {
        // X and its fields, keys and values use 60,001 values; the entries themselves push it over
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 20_000; number++) {
            String entry = "M" + number + "Entry";
            x.addNestedType(DescriptorProto.newBuilder()
                .setName(entry)
                .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                .addField(field("key", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null))
                .addField(field("value", 2, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_BOOL, null)));
            x.addField(field("m" + number, number, FieldDescriptorProto.Label.LABEL_REPEATED, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.X." + entry));
        }
        assertBounded(build(FileDescriptorProto.newBuilder().addMessageType(x), "X"), "t.X");
    }

    @Test
    public void shouldChargeEachWellKnownValueForItsType() {
        // X and its fields use 40,001 values; the StringValue instances push it over
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 40_000; number++) {
            x.addField(field("s" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".google.protobuf.StringValue"));
        }
        assertBounded(build(FileDescriptorProto.newBuilder().addMessageType(x), "X", WrappersProto.getDescriptor()), "t.X");
    }

    @Test
    public void shouldLeaveAMapEmptyWhenItsEntryHasAnotherFieldWithADefault() {
        DescriptorProto.Builder entry = mapEntry("EEntry", FieldDescriptorProto.Type.TYPE_BOOL, null)
            .addField(field("d", 3, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null).toBuilder().setDefaultValue("d".repeat(200_000)));

        assertThat(synthesizeWithinLimits(manyMaps(FileDescriptorProto.newBuilder().setSyntax("proto2"), entry)), is("{\n}"));
    }

    @Test
    public void shouldLeaveAMapEmptyWhenItsValueIsAMapEntry() {
        DescriptorProto.Builder value = mapEntry("V", FieldDescriptorProto.Type.TYPE_BOOL, null)
            .addField(field("x", 3, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.X"));
        DescriptorProto.Builder entry = mapEntry("EEntry", FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.V");

        assertThat(synthesizeWithinLimits(manyMaps(FileDescriptorProto.newBuilder().addMessageType(manyOneofs()).addMessageType(value), entry)), is("{\n}"));
    }

    @Test
    public void shouldLeaveAFieldUnsetWhenItsTypeIsAMapEntry() {
        // each E is past the depth limit
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder()
            .addMessageType(manyOneofs())
            .addMessageType(mapEntry("E", FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.X"));
        for (int level = 0; level < LEVELS; level++) {
            file.addMessageType(DescriptorProto.newBuilder().setName("M" + level)
                .addField(field("next", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.M" + (level + 1))));
        }
        DescriptorProto.Builder last = DescriptorProto.newBuilder().setName("M" + LEVELS);
        for (int number = 1; number <= MAPS; number++) {
            last.addField(field("e" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.E"));
        }

        String json = synthesizeWithinLimits(build(file.addMessageType(last), "M0"));

        assertThat(occurrences(json, "\"next\""), is(LEVELS));
        assertThat(json, not(containsString("\"e1\"")));
    }

    @Test
    public void shouldStopSynthesizingAMessageWhenFieldsMultiplyPastTheBudget() {
        Descriptors.Descriptor descriptor = fanOut(LEVELS, Reference.SINGULAR);

        GrpcException exception = assertThrows(GrpcException.class, () -> synthesizer.synthesizeMessage(descriptor));

        assertThat(exception.getCause(), instanceOf(GeneratedExampleTooLargeException.class));
        assertThat(exception.getMessage(), containsString(GenerationBudget.DEFAULT_MAX_NODES + " values"));
    }

    @Test
    public void shouldSynthesizeTheWholeExampleWhenWithinTheBudget() {
        int levels = 10;
        Descriptors.Descriptor descriptor = fanOut(levels, Reference.SINGULAR);

        String json = synthesizer.synthesizeJson(descriptor, converterFor(descriptor));

        // every one of the 2^levels paths ends in the last type's string field
        assertThat(occurrences(json, "\"leaf\": \"string\""), is(1 << levels));
    }

    @Test
    public void shouldGiveEachSynthesisItsOwnBudget() {
        // about half the node budget each, so a budget shared between calls would fail the third
        Descriptors.Descriptor descriptor = fanOut(13, Reference.SINGULAR);
        GrpcJsonMessageConverter converter = converterFor(descriptor);

        for (int i = 0; i < 3; i++) {
            assertThat(occurrences(synthesizer.synthesizeJson(descriptor, converter), "\"leaf\": \"string\""), is(1 << 13));
        }
    }

    @Test
    public void shouldStopConvertingWhenTheJsonPassesItsLimit() {
        Descriptors.Descriptor descriptor = fanOut(3, Reference.SINGULAR);
        GrpcJsonMessageConverter converter = converterFor(descriptor);
        byte[] bytes = synthesizer.synthesizeMessage(descriptor).toByteArray();
        String unbounded = converter.toJson(bytes, descriptor);

        assertThat(converter.toJson(bytes, descriptor, unbounded.length()), is(unbounded));
        assertThrows(GeneratedExampleTooLargeException.class, () -> converter.toJson(bytes, descriptor, unbounded.length() - 1));
    }

    private void assertBounded(Descriptors.Descriptor descriptor) {
        assertBounded(descriptor, "t.M0");
    }

    private void assertBounded(Descriptors.Descriptor descriptor, String typeName) {
        assertBounded(descriptor, typeName, "it exceeds the limit of " + GenerationBudget.DEFAULT_MAX_NODES + " values");
    }

    private void assertBounded(Descriptors.Descriptor descriptor, String typeName, String limit) {
        GrpcJsonMessageConverter converter = converterFor(descriptor);
        long allocatedBefore = AllocationMeasurement.allocatedBytes();
        long started = System.nanoTime();

        GrpcException exception = assertThrows(GrpcException.class, () -> synthesizer.synthesizeJson(descriptor, converter));

        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        long allocated = AllocationMeasurement.allocatedBytes() - allocatedBefore;
        assertThat(exception.getCause(), instanceOf(GeneratedExampleTooLargeException.class));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("cannot synthesize gRPC example for " + typeName));
        assertThat(exception.getMessage(), containsString(limit));
        assertThat("allocated " + allocated + " bytes", allocated, lessThan(MAX_ALLOCATED_BYTES));
        assertThat("took " + millis + "ms", millis, lessThan(MAX_MILLIS));
    }

    private String synthesizeWithinLimits(Descriptors.Descriptor descriptor) {
        GrpcJsonMessageConverter converter = converterFor(descriptor);
        long allocatedBefore = AllocationMeasurement.allocatedBytes();
        long started = System.nanoTime();

        String json = synthesizer.synthesizeJson(descriptor, converter);

        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        long allocated = AllocationMeasurement.allocatedBytes() - allocatedBefore;
        assertThat("allocated " + allocated + " bytes", allocated, lessThan(MAX_ALLOCATED_BYTES));
        assertThat("took " + millis + "ms", millis, lessThan(MAX_MILLIS));
        return json;
    }

    private static DescriptorProto.Builder mapEntry(String name, FieldDescriptorProto.Type valueType, String valueTypeName) {
        return DescriptorProto.newBuilder()
            .setName(name)
            .setOptions(MessageOptions.newBuilder().setMapEntry(true))
            .addField(field("key", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null))
            .addField(field("value", 2, FieldDescriptorProto.Label.LABEL_OPTIONAL, valueType, valueTypeName));
    }

    /**
     * {@code H} with {@link #MAPS} map fields, each of the given entry type nested in {@code H}.
     */
    private static Descriptors.Descriptor manyMaps(FileDescriptorProto.Builder file, DescriptorProto.Builder entry) {
        DescriptorProto.Builder holder = DescriptorProto.newBuilder().setName("H").addNestedType(entry);
        for (int number = 1; number <= MAPS; number++) {
            holder.addField(field("m" + number, number, FieldDescriptorProto.Label.LABEL_REPEATED, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.H." + entry.getName()));
        }
        return build(file.addMessageType(holder), "H");
    }

    /**
     * Types {@code M0..M<levels>}, each referencing the next type twice, the last holding one string.
     */
    private static Descriptors.Descriptor fanOut(int levels, Reference reference) {
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder()
            .setName("fan_out.proto").setSyntax("proto3").setPackage("t");
        for (int level = 0; level <= levels; level++) {
            DescriptorProto.Builder message = DescriptorProto.newBuilder().setName("M" + level);
            if (level == levels) {
                message.addField(field("leaf", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null));
            } else {
                String next = ".t.M" + (level + 1);
                for (int number = 1; number <= 2; number++) {
                    switch (reference) {
                        case SINGULAR:
                            message.addField(field("f" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, next));
                            break;
                        case REPEATED:
                            message.addField(field("f" + number, number, FieldDescriptorProto.Label.LABEL_REPEATED, FieldDescriptorProto.Type.TYPE_MESSAGE, next));
                            break;
                        case MAP:
                            String entry = "F" + number + "Entry";
                            message.addNestedType(DescriptorProto.newBuilder()
                                .setName(entry)
                                .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                .addField(field("key", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_STRING, null))
                                .addField(field("value", 2, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, next)));
                            message.addField(field("f" + number, number, FieldDescriptorProto.Label.LABEL_REPEATED, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.M" + level + "." + entry));
                            break;
                        default:
                            throw new IllegalArgumentException(reference.name());
                    }
                }
            }
            file.addMessageType(message);
        }
        try {
            return Descriptors.FileDescriptor.buildFrom(file.build(), new Descriptors.FileDescriptor[0]).findMessageTypeByName("M0");
        } catch (Descriptors.DescriptorValidationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code X} has {@link #MANY} oneofs and a {@code Y}; {@code Y} references {@code X}
     * {@link #MANY} times, and each reference is left at its default because {@code X} is on the path.
     */
    private static Descriptors.Descriptor manyOneofsBehindTheRecursionGuard() {
        DescriptorProto.Builder x = manyOneofs();
        x.addField(field("y", MANY + 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.Y"));
        DescriptorProto.Builder y = DescriptorProto.newBuilder().setName("Y");
        for (int number = 1; number <= MANY; number++) {
            y.addField(field("b" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.X"));
        }
        return build(FileDescriptorProto.newBuilder().addMessageType(x).addMessageType(y), "X");
    }

    /**
     * A chain {@code M0..M25} whose last type references {@code X}, which has {@link #MANY} oneofs,
     * {@link #MANY} times; each {@code X} is past the depth limit, so is left empty.
     */
    private static Descriptors.Descriptor manyOneofsBeyondTheDepthLimit() {
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder().addMessageType(manyOneofs());
        for (int level = 0; level < LEVELS; level++) {
            file.addMessageType(DescriptorProto.newBuilder().setName("M" + level)
                .addField(field("next", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.M" + (level + 1))));
        }
        DescriptorProto.Builder last = DescriptorProto.newBuilder().setName("M" + LEVELS);
        for (int number = 1; number <= MANY; number++) {
            last.addField(field("b" + number, number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, ".t.X"));
        }
        return build(file.addMessageType(last), "M0");
    }

    /**
     * A chain {@code M0..M24} ending in {@code X}, the deepest message still built, whose bool fields
     * stay within the value and character budget but whose JSON, indented 52 spaces per field,
     * passes 4,000,000 characters.
     */
    private static Descriptors.Descriptor wideMessageAtTheDepthLimit() {
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder();
        for (int level = 0; level < LEVELS; level++) {
            String next = level + 1 < LEVELS ? ".t.M" + (level + 1) : ".t.X";
            file.addMessageType(DescriptorProto.newBuilder().setName("M" + level)
                .addField(field("next", 1, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_MESSAGE, next)));
        }
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int number = 1; number <= 49_950; number++) {
            x.addField(field(String.format("f%019d", number), number, FieldDescriptorProto.Label.LABEL_OPTIONAL, FieldDescriptorProto.Type.TYPE_BOOL, null));
        }
        return build(file.addMessageType(x), "M0");
    }

    private static DescriptorProto.Builder manyOneofs() {
        DescriptorProto.Builder x = DescriptorProto.newBuilder().setName("X");
        for (int index = 0; index < MANY; index++) {
            x.addOneofDecl(OneofDescriptorProto.newBuilder().setName("o" + index));
            x.addField(FieldDescriptorProto.newBuilder().setName("a" + index).setNumber(index + 1).setOneofIndex(index)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL).setType(FieldDescriptorProto.Type.TYPE_BOOL));
        }
        return x;
    }

    private static Descriptors.Descriptor build(FileDescriptorProto.Builder file, String messageName, Descriptors.FileDescriptor... dependencies) {
        if (!file.hasSyntax()) {
            file.setSyntax("proto3");
        }
        for (Descriptors.FileDescriptor dependency : dependencies) {
            file.addDependency(dependency.getName());
        }
        try {
            return Descriptors.FileDescriptor.buildFrom(file.setName("budget.proto").setPackage("t").build(), dependencies)
                .findMessageTypeByName(messageName);
        } catch (Descriptors.DescriptorValidationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Label label, FieldDescriptorProto.Type type, String typeName) {
        FieldDescriptorProto.Builder field = FieldDescriptorProto.newBuilder()
            .setName(name).setNumber(number).setLabel(label).setType(type);
        if (typeName != null) {
            field.setTypeName(typeName);
        }
        return field.build();
    }

    private static GrpcJsonMessageConverter converterFor(Descriptors.Descriptor descriptor) {
        return new GrpcJsonMessageConverter(TypeRegistry.newBuilder().add(descriptor.getFile().getMessageTypes()).build());
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int index = text.indexOf(part); index >= 0; index = text.indexOf(part, index + part.length())) {
            count++;
        }
        return count;
    }
}
