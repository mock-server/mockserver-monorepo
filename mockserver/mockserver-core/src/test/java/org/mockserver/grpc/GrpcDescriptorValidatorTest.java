package org.mockserver.grpc;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.logging.MockServerLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Descriptor sets are validated once, when they are loaded: a set that breaks a rule is refused whole, with a message
 * naming the type and the rule, and every descriptor {@code protoc} produces still loads.
 */
public class GrpcDescriptorValidatorTest {

    private static final String PACKAGE = "p";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private GrpcProtoDescriptorStore store;

    @Before
    public void setUp() {
        store = new GrpcProtoDescriptorStore(new MockServerLogger());
    }

    // map entry structure

    @Test
    public void shouldLoadMapField() {
        store.loadDescriptorSet(set(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue()))));

        assertThat(store.getMethod("p.S", "M"), is(notNullValue()));
        assertThat(store.getMethod("p.S", "M").getInputType().findFieldByName("tags").isMapField(), is(true));
    }

    @Test
    public void shouldRejectMapEntryWithExtraField() {
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue(), scalar("extra", 3, Type.TYPE_STRING)))),
            "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithExtraFieldEvenWhenNoFieldUsesIt() {
        assertRejected(set(outer(null, entry("TagsEntry", stringKey(), stringValue(), scalar("extra", 3, Type.TYPE_STRING)))),
            "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithOnlyOneField() {
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", stringKey()))),
            "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithOneof() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey().setOneofIndex(0), stringValue())
            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"));
        assertRejected(set(outer(mapField("tags"), entry)), "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithNestedType() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), stringValue()).addNestedType(DescriptorProto.newBuilder().setName("Nested"));
        assertRejected(set(outer(mapField("tags"), entry)), "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithNestedEnum() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), stringValue())
            .addEnumType(EnumDescriptorProto.newBuilder().setName("Kind").addValue(EnumValueDescriptorProto.newBuilder().setName("KIND_UNSPECIFIED").setNumber(0)));
        assertRejected(set(outer(mapField("tags"), entry)), "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryWithExtensionRange() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), stringValue())
            .addExtensionRange(DescriptorProto.ExtensionRange.newBuilder().setStart(100).setEnd(200));
        assertRejected(proto2Set(outer(mapField("tags"), entry)), "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapEntryDeclaringExtension() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), stringValue())
            .addExtension(scalar("ext", 100, Type.TYPE_STRING).setExtendee(".p.Base"));
        FileDescriptorProto.Builder file = proto2File(outer(mapField("tags"), entry))
            .addMessageType(DescriptorProto.newBuilder().setName("Base").addExtensionRange(DescriptorProto.ExtensionRange.newBuilder().setStart(100).setEnd(200)));
        assertRejected(FileDescriptorSet.newBuilder().addFile(file).build(), "message type 'p.Outer.TagsEntry' is marked map_entry but does not have exactly a key and a value field");
    }

    @Test
    public void shouldRejectMapKeyOfNonKeyType() {
        for (Type keyType : new Type[]{Type.TYPE_DOUBLE, Type.TYPE_FLOAT, Type.TYPE_BYTES}) {
            assertRejected(set(outer(mapField("tags"), entry("TagsEntry", scalar("key", 1, keyType), stringValue()))),
                "message type 'p.Outer.TagsEntry' is marked map_entry but its key field is " + keyType);
        }
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", scalar("key", 1, Type.TYPE_MESSAGE).setTypeName(".p.Outer"), stringValue()))),
            "its key field is TYPE_MESSAGE");
    }

    @Test
    public void shouldRejectMapKeyThatIsNotSingularFieldOne() {
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", scalar("key", 3, Type.TYPE_STRING), stringValue()))),
            "its first field is not a singular field named 'key' with number 1");
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", scalar("k", 1, Type.TYPE_STRING), stringValue()))),
            "its first field is not a singular field named 'key' with number 1");
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", scalar("key", 1, Type.TYPE_STRING).setLabel(Label.LABEL_REPEATED), stringValue()))),
            "its first field is not a singular field named 'key' with number 1");
    }

    @Test
    public void shouldRejectMapValueThatIsNotSingularFieldTwo() {
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", stringKey(), scalar("value", 3, Type.TYPE_STRING)))),
            "its second field is not a singular field named 'value' with number 2");
        assertRejected(set(outer(mapField("tags"), entry("TagsEntry", stringKey(), scalar("value", 2, Type.TYPE_STRING).setLabel(Label.LABEL_REPEATED)))),
            "its second field is not a singular field named 'value' with number 2");
    }

    @Test
    public void shouldRejectMapValueThatIsGroup() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), scalar("value", 2, Type.TYPE_GROUP).setTypeName(".p.Outer.Value"));
        assertRejected(proto2Set(outer(mapField("tags"), entry).addNestedType(DescriptorProto.newBuilder().setName("Value"))),
            "message type 'p.Outer.TagsEntry' is marked map_entry but its value field is a group");
    }

    @Test
    public void shouldLoadMapOfEveryKeyTypeWithMessageValue() {
        Type[] keyTypes = {Type.TYPE_INT32, Type.TYPE_INT64, Type.TYPE_UINT32, Type.TYPE_UINT64, Type.TYPE_SINT32, Type.TYPE_SINT64,
            Type.TYPE_FIXED32, Type.TYPE_FIXED64, Type.TYPE_SFIXED32, Type.TYPE_SFIXED64, Type.TYPE_BOOL, Type.TYPE_STRING};
        DescriptorProto.Builder outer = DescriptorProto.newBuilder().setName("Outer");
        for (int i = 0; i < keyTypes.length; i++) {
            String fieldName = "map_" + i;
            outer.addField(mapField(fieldName).setNumber(i + 1))
                .addNestedType(entry(GrpcDescriptorValidator.mapEntryName(fieldName), scalar("key", 1, keyTypes[i]), scalar("value", 2, Type.TYPE_MESSAGE).setTypeName(".p.Outer")));
        }

        store.loadDescriptorSet(set(outer));

        assertThat(store.getMethod("p.S", "M").getInputType().getFields(), everyItem(hasProperty("mapField", is(true))));
    }

    // map entry usage

    @Test
    public void shouldRejectMapEntryUsedAsSingularField() {
        FieldDescriptorProto.Builder singular = mapField("tags").setLabel(Label.LABEL_OPTIONAL);
        assertRejected(set(outer(singular, entry("TagsEntry", stringKey(), stringValue()))),
            "field 'p.Outer.tags' uses map_entry message type 'p.Outer.TagsEntry' but is not the repeated map field declared for it");
    }

    @Test
    public void shouldRejectMapEntryUsedFromAnotherMessage() {
        FileDescriptorProto.Builder file = file(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue())))
            .addMessageType(DescriptorProto.newBuilder().setName("Other").addField(mapField("tags")));
        assertRejected(FileDescriptorSet.newBuilder().addFile(file).build(), "field 'p.Other.tags' uses map_entry message type 'p.Outer.TagsEntry'");
    }

    @Test
    public void shouldRejectMapEntryUsedByFieldItIsNotNamedFor() {
        assertRejected(set(outer(mapField("labels").setTypeName(".p.Outer.TagsEntry"), entry("TagsEntry", stringKey(), stringValue()))),
            "field 'p.Outer.labels' uses map_entry message type 'p.Outer.TagsEntry'");
    }

    @Test
    public void shouldRejectMapEntryUsedAsMapValue() {
        DescriptorProto.Builder entry = entry("TagsEntry", stringKey(), scalar("value", 2, Type.TYPE_MESSAGE).setTypeName(".p.Outer.TagsEntry"));
        assertRejected(set(outer(mapField("tags"), entry)), "field 'p.Outer.TagsEntry.value' uses map_entry message type 'p.Outer.TagsEntry'");
    }

    @Test
    public void shouldRejectMapEntryUsedAsExtension() {
        FileDescriptorProto.Builder file = proto2File(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue()))
            .addExtensionRange(DescriptorProto.ExtensionRange.newBuilder().setStart(100).setEnd(200)))
            .addExtension(mapField("tags").setNumber(100).setExtendee(".p.Outer"));
        assertRejected(FileDescriptorSet.newBuilder().addFile(file).build(), "field 'p.tags' uses map_entry message type 'p.Outer.TagsEntry'");
    }

    @Test
    public void shouldRejectMapEntryUsedFromLaterUpload() {
        store.loadDescriptorSet(set(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue()))));

        FileDescriptorProto later = FileDescriptorProto.newBuilder()
            .setName("later.proto").setPackage("q").setSyntax("proto3").addDependency("x.proto")
            .addMessageType(DescriptorProto.newBuilder().setName("Later").addField(mapField("tags").setLabel(Label.LABEL_OPTIONAL)))
            .build();
        FileDescriptorSet laterSet = FileDescriptorSet.newBuilder().addFile(file(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue())))).addFile(later).build();

        assertRejected(laterSet, "field 'q.Later.tags' uses map_entry message type 'p.Outer.TagsEntry'");
    }

    @Test
    public void shouldLoadMapEntryUsedOnlyAsMethodTypeOrNotAtAll() {
        FileDescriptorProto.Builder file = file(outer(null, entry("TagsEntry", stringKey(), stringValue())))
            .addMessageType(entry("TopLevelEntry", stringKey(), stringValue()))
            .setService(0, ServiceDescriptorProto.newBuilder().setName("S")
                .addMethod(MethodDescriptorProto.newBuilder().setName("M").setInputType(".p.Outer.TagsEntry").setOutputType(".p.TopLevelEntry")));

        store.loadDescriptorSet(FileDescriptorSet.newBuilder().addFile(file).build().toByteArray());

        assertThat(store.getMethod("p.S", "M").getInputType().getFullName(), is("p.Outer.TagsEntry"));
    }

    @Test
    public void shouldDeriveMapEntryNameAsProtocDoes() {
        assertThat(GrpcDescriptorValidator.mapEntryName("tags"), is("TagsEntry"));
        assertThat(GrpcDescriptorValidator.mapEntryName("snake_case_name"), is("SnakeCaseNameEntry"));
        assertThat(GrpcDescriptorValidator.mapEntryName("_leading"), is("LeadingEntry"));
        assertThat(GrpcDescriptorValidator.mapEntryName("trailing_"), is("TrailingEntry"));
        assertThat(GrpcDescriptorValidator.mapEntryName("map_2d__x"), is("Map2dXEntry"));
        assertThat(GrpcDescriptorValidator.mapEntryName("camelCase"), is("CamelCaseEntry"));
    }

    // oneofs and sizes

    @Test
    public void shouldRejectEmptyOneof() {
        DescriptorProto.Builder outer = outer(scalar("a", 1, Type.TYPE_STRING), null).addOneofDecl(OneofDescriptorProto.newBuilder().setName("empty"));
        assertRejected(set(outer), "message type 'p.Outer' declares oneof 'empty' with no fields; every oneof must have at least one field");
    }

    @Test
    public void shouldLoadOneofAndProto3Optional() {
        DescriptorProto.Builder outer = outer(scalar("a", 1, Type.TYPE_STRING).setOneofIndex(0), null)
            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
            .addField(scalar("b", 2, Type.TYPE_INT32).setOneofIndex(1).setProto3Optional(true))
            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("_b"));

        store.loadDescriptorSet(set(outer));

        assertThat(store.getMethod("p.S", "M").getInputType().getOneofs(), hasSize(2));
    }

    @Test
    public void shouldLimitFieldsPerMessage() {
        new GrpcProtoDescriptorStore(new MockServerLogger()).loadDescriptorSet(set(wide(GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE, 0)));

        assertRejected(set(wide(GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE + 1, 0)),
            "message type 'p.Outer' declares " + (GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE + 1) + " fields, proto3 optional fields included, more than the "
                + GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE + " allowed");
    }

    @Test
    public void shouldLimitOneofsPerMessage() {
        new GrpcProtoDescriptorStore(new MockServerLogger()).loadDescriptorSet(set(wide(GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE, GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE)));

        assertRejected(set(wide(GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE + 1, GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE + 1)),
            "message type 'p.Outer' declares " + (GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE + 1) + " oneofs, more than the " + GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE
                + " allowed per message type (proto3 optional fields are not counted as oneofs)");
    }

    @Test
    public void shouldCountProto3OptionalFieldsAsFieldsNotOneofs() {
        int optionalFields = GrpcDescriptorValidator.MAX_ONEOFS_PER_MESSAGE + 1;
        new GrpcProtoDescriptorStore(new MockServerLogger()).loadDescriptorSet(set(optionalFields(optionalFields)));
        new GrpcProtoDescriptorStore(new MockServerLogger()).loadDescriptorSet(set(optionalFields(GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE)));

        assertRejected(set(optionalFields(GrpcDescriptorValidator.MAX_FIELDS_PER_MESSAGE + 1)), "fields, proto3 optional fields included, more than the");
    }

    // loading

    @Test
    public void shouldRejectImportCycle() {
        FileDescriptorProto a = FileDescriptorProto.newBuilder().setName("a.proto").setPackage("a").addDependency("b.proto").build();
        FileDescriptorProto b = FileDescriptorProto.newBuilder().setName("b.proto").setPackage("b").addDependency("a.proto").build();

        assertRejected(FileDescriptorSet.newBuilder().addFile(a).addFile(b).build(), "imports itself through its dependencies");
        assertRejected(FileDescriptorSet.newBuilder().addFile(FileDescriptorProto.newBuilder().setName("self.proto").addDependency("self.proto")).build(),
            "file 'self.proto' imports itself through its dependencies");
    }

    @Test
    public void shouldLimitImportChainLength() {
        for (boolean publicImports : new boolean[]{false, true}) {
            for (boolean leafFirst : new boolean[]{false, true}) {
                new GrpcProtoDescriptorStore(new MockServerLogger()).loadDescriptorSet(importChain("a", GrpcDescriptorValidator.MAX_IMPORT_DEPTH, publicImports, leafFirst).toByteArray());

                assertRejected(importChain("b", GrpcDescriptorValidator.MAX_IMPORT_DEPTH + 1, publicImports, leafFirst), "has a chain of imports longer than the "
                    + GrpcDescriptorValidator.MAX_IMPORT_DEPTH + " files allowed");
                assertRejected(importChain("c", 10_000, publicImports, leafFirst), "has a chain of imports longer than the");
            }
        }
    }

    @Test
    public void shouldLimitImportChainLengthAcrossLoads() {
        store.loadDescriptorSet(importChain("f", GrpcDescriptorValidator.MAX_IMPORT_DEPTH, true, false).toByteArray());
        FileDescriptorProto extending = FileDescriptorProto.newBuilder().setName("extending.proto").addDependency("f0.proto").addPublicDependency(0).build();
        FileDescriptorSet extendingSet = FileDescriptorSet.newBuilder().addFile(extending).addFile(FileDescriptorProto.newBuilder().setName("f0.proto")).build();

        assertRejected(extendingSet, "file 'extending.proto' has a chain of imports longer than the " + GrpcDescriptorValidator.MAX_IMPORT_DEPTH + " files allowed");
    }

    @Test
    public void shouldLoadNothingFromSetWithOneInvalidFile() throws Exception {
        store.loadDescriptorSetFromPath(Paths.get("src/test/resources/grpc/greeting.dsc"));
        GrpcJsonMessageConverter converterBefore = store.getConverter();
        FileDescriptorProto valid = FileDescriptorProto.newBuilder().setName("valid.proto").setPackage("v").setSyntax("proto3")
            .addMessageType(DescriptorProto.newBuilder().setName("Ok"))
            .addService(ServiceDescriptorProto.newBuilder().setName("ValidService")
                .addMethod(MethodDescriptorProto.newBuilder().setName("M").setInputType(".v.Ok").setOutputType(".v.Ok")))
            .build();
        FileDescriptorSet mixed = FileDescriptorSet.newBuilder()
            .addFile(valid)
            .addFile(file(outer(mapField("tags").setLabel(Label.LABEL_OPTIONAL), entry("TagsEntry", stringKey(), stringValue()))))
            .build();

        assertRejected(mixed, "field 'p.Outer.tags' uses map_entry message type");

        assertThat(store.getService("v.ValidService"), is(nullValue()));
        assertThat(store.getAllServices().keySet(), contains("com.example.grpc.GreetingService"));
        assertThat(store.getConverter(), is(sameInstance(converterBefore)));
    }

    @Test
    public void shouldRejectInvalidDescriptorFromPathAndSkipItInDirectory() throws Exception {
        Path directory = temporaryFolder.newFolder("descriptors").toPath();
        Files.copy(Paths.get("src/test/resources/grpc/greeting.dsc"), directory.resolve("greeting.dsc"));
        Files.write(directory.resolve("invalid.desc"), set(outer(null, entry("TagsEntry", stringKey(), stringValue(), scalar("extra", 3, Type.TYPE_STRING)))));

        GrpcDescriptorValidationException rejected = assertThrows(GrpcDescriptorValidationException.class, () -> store.loadDescriptorSetFromPath(directory.resolve("invalid.desc")));
        assertThat(rejected.getMessage(), containsString("'p.Outer.TagsEntry' is marked map_entry"));
        assertThat(rejected.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.INVALID_ARGUMENT));

        store.loadDescriptorDirectory(directory);

        assertThat(store.getAllServices().keySet(), contains("com.example.grpc.GreetingService"));
    }

    @Test
    public void shouldStillLoadRepositoryDescriptorSets() {
        for (String name : new String[]{"greeting.dsc", "orders.dsc", "catalog.dsc"}) {
            GrpcProtoDescriptorStore fresh = new GrpcProtoDescriptorStore(new MockServerLogger());
            fresh.loadDescriptorSetFromPath(Paths.get("src/test/resources/grpc/" + name));
            assertThat(name, fresh.hasServices(), is(true));
        }
    }

    @Test
    public void shouldLeaveNoMethodForConversionWhenDescriptorIsRejected() {
        byte[][] rejectedSets = {
            set(outer(mapField("tags"), entry("TagsEntry", stringKey(), stringValue(), scalar("extra", 3, Type.TYPE_STRING)))),
            set(outer(scalar("a", 1, Type.TYPE_STRING), null).addOneofDecl(OneofDescriptorProto.newBuilder().setName("empty")))
        };
        for (byte[] rejectedSet : rejectedSets) {
            assertThrows(GrpcDescriptorValidationException.class, () -> store.loadDescriptorSet(rejectedSet));

            assertThat(store.getMethod("p.S", "M"), is(nullValue()));
            assertThat(store.hasServices(), is(false));
            assertThat(store.getConverter().getTypeRegistry().find("p.Outer"), is(nullValue()));
        }
    }

    // helpers

    private void assertRejected(FileDescriptorSet descriptorSet, String messageFragment) {
        assertRejected(descriptorSet.toByteArray(), messageFragment);
    }

    private void assertRejected(byte[] descriptorSet, String messageFragment) {
        java.util.Set<String> servicesBefore = store.getAllServices().keySet();
        GrpcDescriptorValidationException rejected = assertThrows(GrpcDescriptorValidationException.class, () -> store.loadDescriptorSet(descriptorSet));
        assertThat(rejected.getMessage(), startsWith("invalid gRPC descriptor: "));
        assertThat(rejected.getMessage(), containsString(messageFragment));
        assertThat(store.getAllServices().keySet(), is(servicesBefore));
    }

    private static DescriptorProto.Builder outer(FieldDescriptorProto.Builder field, DescriptorProto.Builder nested) {
        DescriptorProto.Builder outer = DescriptorProto.newBuilder().setName("Outer");
        if (field != null) {
            outer.addField(field);
        }
        if (nested != null) {
            outer.addNestedType(nested);
        }
        return outer;
    }

    private static DescriptorProto.Builder entry(String name, FieldDescriptorProto.Builder... fields) {
        DescriptorProto.Builder entry = DescriptorProto.newBuilder().setName(name).setOptions(MessageOptions.newBuilder().setMapEntry(true));
        for (FieldDescriptorProto.Builder field : fields) {
            entry.addField(field);
        }
        return entry;
    }

    private static DescriptorProto.Builder wide(int fields, int oneofs) {
        DescriptorProto.Builder outer = DescriptorProto.newBuilder().setName("Outer");
        for (int i = 0; i < fields; i++) {
            FieldDescriptorProto.Builder field = scalar("f" + i, i + 1, Type.TYPE_INT32);
            if (i < oneofs) {
                field.setOneofIndex(i);
                outer.addOneofDecl(OneofDescriptorProto.newBuilder().setName("o" + i));
            }
            outer.addField(field);
        }
        return outer;
    }

    private static DescriptorProto.Builder optionalFields(int fields) {
        DescriptorProto.Builder outer = DescriptorProto.newBuilder().setName("Outer");
        for (int i = 0; i < fields; i++) {
            outer.addField(scalar("f" + i, i + 1, Type.TYPE_INT32).setOneofIndex(i).setProto3Optional(true));
            outer.addOneofDecl(OneofDescriptorProto.newBuilder().setName("_f" + i));
        }
        return outer;
    }

    private static FileDescriptorSet importChain(String prefix, int length, boolean publicImports, boolean leafFirst) {
        FileDescriptorSet.Builder chain = FileDescriptorSet.newBuilder();
        for (int position = 0; position < length; position++) {
            int i = leafFirst ? length - 1 - position : position;
            FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder().setName(prefix + i + ".proto").setSyntax("proto3");
            if (i + 1 < length) {
                file.addDependency(prefix + (i + 1) + ".proto");
                if (publicImports) {
                    file.addPublicDependency(0);
                }
            }
            chain.addFile(file);
        }
        return chain.build();
    }

    private static FieldDescriptorProto.Builder mapField(String name) {
        return FieldDescriptorProto.newBuilder().setName(name).setNumber(1).setLabel(Label.LABEL_REPEATED).setType(Type.TYPE_MESSAGE)
            .setTypeName(".p.Outer." + GrpcDescriptorValidator.mapEntryName(name));
    }

    private static FieldDescriptorProto.Builder stringKey() {
        return scalar("key", 1, Type.TYPE_STRING);
    }

    private static FieldDescriptorProto.Builder stringValue() {
        return scalar("value", 2, Type.TYPE_STRING);
    }

    private static FieldDescriptorProto.Builder scalar(String name, int number, Type type) {
        return FieldDescriptorProto.newBuilder().setName(name).setNumber(number).setLabel(Label.LABEL_OPTIONAL).setType(type);
    }

    private static FileDescriptorProto.Builder file(DescriptorProto.Builder outer) {
        return withService(FileDescriptorProto.newBuilder().setName("x.proto").setPackage(PACKAGE).setSyntax("proto3").addMessageType(outer));
    }

    private static FileDescriptorProto.Builder proto2File(DescriptorProto.Builder outer) {
        return withService(FileDescriptorProto.newBuilder().setName("x.proto").setPackage(PACKAGE).setSyntax("proto2").addMessageType(outer));
    }

    private static FileDescriptorProto.Builder withService(FileDescriptorProto.Builder file) {
        return file.addService(ServiceDescriptorProto.newBuilder().setName("S")
            .addMethod(MethodDescriptorProto.newBuilder().setName("M").setInputType(".p.Outer").setOutputType(".p.Outer")));
    }

    private static byte[] set(DescriptorProto.Builder outer) {
        return FileDescriptorSet.newBuilder().addFile(file(outer)).build().toByteArray();
    }

    private static byte[] proto2Set(DescriptorProto.Builder outer) {
        return FileDescriptorSet.newBuilder().addFile(proto2File(outer)).build().toByteArray();
    }
}
