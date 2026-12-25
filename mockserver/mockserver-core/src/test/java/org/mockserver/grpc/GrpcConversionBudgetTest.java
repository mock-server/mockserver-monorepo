package org.mockserver.grpc;

import com.google.protobuf.AnyProto;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED;
import static com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;

/**
 * Every conversion between protobuf and JSON stays within a budget that grows linearly with the message,
 * whatever the shape of its descriptor. The inputs are small; {@code maxGrpcMessageSize} is lowered so that
 * they are above the size below which every message gets the same limits.
 */
public class GrpcConversionBudgetTest {

    private static final int OPTIONAL_FIELDS = 64;

    // limits apply to messages over 1 KiB
    private static final Configuration CONFIGURATION = configuration();

    /**
     * Every limit set on the instance, so a test that changes the static properties cannot affect these.
     */
    private static Configuration configuration() {
        return new Configuration()
            .maxGrpcMessageSize(64 * 1024)
            .maxGrpcConversionMemoryFactor(GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR)
            .maxGrpcConversionJsonFactor(GrpcConversionBudget.DEFAULT_MAX_JSON_FACTOR);
    }

    @Test
    public void shouldScaleTheLimitsWithTheMessageAndNotBelowAFloor() {
        GrpcConversionBudget small = GrpcConversionBudget.forMessage(10, CONFIGURATION);
        assertThat(small.memoryLimit(), is(1024L * GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR));
        assertThat(small.jsonLimit(), is(1024L * GrpcConversionBudget.DEFAULT_MAX_JSON_FACTOR));

        GrpcConversionBudget large = GrpcConversionBudget.forMessage(10_000, configuration().maxGrpcConversionMemoryFactor(3L).maxGrpcConversionJsonFactor(2L));
        assertThat(large.memoryLimit(), is(30_000L));
        assertThat(large.jsonLimit(), is(20_000L));
    }

    @Test
    public void shouldRefuseAMessageWhoseDecodedFormIsManyTimesItsSize() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        Descriptors.Descriptor wide = converter.getTypeRegistry().find("budget.Wide");
        byte[] bytes = repeatedEmpty(1001, 2000);

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(bytes, wide));

        assertThat(refused.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(refused.getMessage(), containsString("decoded size of gRPC message exceeded maximum of " + GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR * bytes.length + " bytes, set by maxGrpcConversionMemoryFactor"));
    }

    @Test
    public void shouldEnforceTheMemoryFactorSetOnTheConfiguration() throws IOException {
        Configuration raised = configuration().maxGrpcConversionMemoryFactor(1_000L);
        GrpcJsonMessageConverter converter = store(raised, wideFile()).getConverter();
        Descriptors.Descriptor wide = converter.getTypeRegistry().find("budget.Wide");
        byte[] bytes = repeatedEmpty(1001, 2000);

        assertThat(converter.toJson(bytes, wide), is(printed(converter, wide, bytes)));

        Configuration lowered = configuration().maxGrpcConversionMemoryFactor(1L);
        GrpcJsonMessageConverter strict = store(lowered, wideFile()).getConverter();
        byte[] ordinary = wideWithValues(strict.getTypeRegistry().find("budget.Wide"), 100);
        assertThrows(GrpcConversionLimitException.class, () -> strict.toJson(ordinary, strict.getTypeRegistry().find("budget.Wide")));
    }

    @Test
    public void shouldConvertAnOrdinaryMessageOfTheSameTypeUnchanged() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        Descriptors.Descriptor wide = converter.getTypeRegistry().find("budget.Wide");
        byte[] bytes = wideWithValues(wide, 2000);

        String json = converter.toJson(bytes, wide);

        assertThat(json, is(printed(converter, wide, bytes)));
        assertThat(converter.toProtobuf(json, wide), is(parsed(converter, wide, json)));
    }

    @Test
    public void shouldRefuseJsonThatWouldBeManyTimesItsSize() {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        Descriptors.Descriptor wide = converter.getTypeRegistry().find("budget.Wide");
        StringBuilder json = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 2000; i++) {
            json.append(i == 0 ? "{}" : ",{}");
        }
        String body = json.append("]}").toString();

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toProtobuf(body, wide));

        assertThat(refused.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(refused.getMessage(), containsString("decoded size of gRPC message exceeded maximum"));
    }

    @Test
    public void shouldRefuseMessagesWhoseIndentationIsManyTimesTheirSize() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, nodeFile()).getConverter();
        Descriptors.Descriptor node = converter.getTypeRegistry().find("budget.Node");
        byte[] bytes = nested(1, repeatedEmpty(2, 3000), 60);

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(bytes, node));

        assertThat(refused.getMessage(), containsString("JSON of gRPC message exceeded maximum of " + 32 * bytes.length + " characters"));
    }

    @Test
    public void shouldRefuseThatIndentationBeforeDecodingTheMessage() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, nodeFile()).getConverter();
        Descriptors.Descriptor node = converter.getTypeRegistry().find("budget.Node");
        byte[] bytes = nested(1, repeatedEmpty(2, 3000), 60);
        GrpcConversionCharge charge = new GrpcConversionCharge(Long.MAX_VALUE, 32L * bytes.length);

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class,
            () -> GrpcProtobufCostScanner.scan(bytes, node, converter.costModel(), charge, 0, 0));

        assertThat(refused.getMessage(), containsString("JSON of gRPC message exceeded maximum of " + 32 * bytes.length + " characters"));
    }

    @Test
    public void shouldEnforceTheJsonFactorSetOnTheConfiguration() throws IOException {
        Configuration raised = configuration().maxGrpcConversionJsonFactor(1_000L);
        GrpcJsonMessageConverter converter = store(raised, nodeFile()).getConverter();
        Descriptors.Descriptor node = converter.getTypeRegistry().find("budget.Node");
        byte[] bytes = nested(1, repeatedEmpty(2, 3000), 60);

        assertThat(converter.toJson(bytes, node), is(printed(converter, node, bytes)));
    }

    @Test
    public void shouldStopPrintingAtTheJsonLimit() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, namedFile()).getConverter();
        Descriptors.Descriptor named = converter.getTypeRegistry().find("budget.Named");
        // a long field name is printed for every element, but costs nothing on the wire
        ByteArrayOutputStream element = new ByteArrayOutputStream();
        CodedOutputStream elementOut = CodedOutputStream.newInstance(element);
        elementOut.writeInt32(1, 1);
        elementOut.flush();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(all);
        for (int i = 0; i < 2000; i++) {
            out.writeByteArray(2, element.toByteArray());
        }
        out.flush();
        byte[] bytes = all.toByteArray();

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(bytes, named));

        assertThat(refused.getMessage(), containsString("JSON of gRPC message exceeded maximum of " + 32 * bytes.length + " characters"));
    }

    @Test
    public void shouldCountNestingAcrossEveryAny() {
        // the default limits, so it is the nesting that is refused
        GrpcJsonMessageConverter converter = store(configuration().maxGrpcMessageSize(4 * 1024 * 1024), AnyProto.getDescriptor().toProto()).getConverter();
        Descriptors.Descriptor any = converter.getTypeRegistry().find("google.protobuf.Any");

        byte[] shallow = nestedAny(any, ByteString.EMPTY, "google.protobuf.Any", 50);
        assertThat(converter.toJson(shallow, any), is(printed(converter, any, shallow)));

        byte[] deep = nestedAny(any, ByteString.EMPTY, "google.protobuf.Any", 150);
        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(deep, any));
        assertThat(refused.getMessage(), containsString("nesting exceeded maximum depth of 100"));
    }

    @Test
    public void shouldChargeEachAnyContentWhereThePrinterDecodesIt() {
        Configuration configuration = configuration().maxGrpcConversionMemoryFactor(16L);
        GrpcJsonMessageConverter converter = store(configuration, AnyProto.getDescriptor().toProto(), blobFile()).getConverter();
        Descriptors.Descriptor any = converter.getTypeRegistry().find("google.protobuf.Any");
        Descriptors.Descriptor blob = converter.getTypeRegistry().find("budget.Blob");
        ByteString payload = DynamicMessage.newBuilder(blob).setField(blob.findFieldByName("data"), ByteString.copyFrom(new byte[8 * 1024])).build().toByteString();

        // each level's content is decoded again by the printer, so the decoded size grows with the depth
        byte[] few = nestedAny(any, payload, "budget.Blob", 2);
        assertThat(converter.toJson(few, any), is(printed(converter, any, few)));

        byte[] many = nestedAny(any, payload, "budget.Blob", 30);
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(many, any));
    }

    @Test
    public void shouldChargeTheContentOfAnAnyMergedFromTwoOccurrences() throws IOException {
        Configuration configuration = configuration().maxGrpcConversionMemoryFactor(2L);
        GrpcJsonMessageConverter converter = store(configuration, AnyProto.getDescriptor().toProto(), blobFile(), holderFile()).getConverter();
        Descriptors.Descriptor any = converter.getTypeRegistry().find("google.protobuf.Any");
        Descriptors.Descriptor blob = converter.getTypeRegistry().find("budget.Blob");
        Descriptors.Descriptor holder = converter.getTypeRegistry().find("budget.Holder");
        ByteString payload = DynamicMessage.newBuilder(blob).setField(blob.findFieldByName("data"), ByteString.copyFrom(new byte[8 * 1024])).build().toByteString();
        ByteString typeUrlOnly = DynamicMessage.newBuilder(any).setField(any.findFieldByName("type_url"), "type.googleapis.com/budget.Blob").build().toByteString();
        ByteString valueOnly = DynamicMessage.newBuilder(any).setField(any.findFieldByName("value"), payload).build().toByteString();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeBytes(1, typeUrlOnly);
        out.writeBytes(1, valueOnly);
        out.flush();
        byte[] split = bytes.toByteArray();
        byte[] joined = DynamicMessage.newBuilder(holder).setField(holder.findFieldByName("item"), DynamicMessage.parseFrom(any, typeUrlOnly.concat(valueOnly))).build().toByteArray();

        // decoding merges the two occurrences into one Any, whose content the printer decodes
        assertThat(DynamicMessage.parseFrom(holder, split), is(DynamicMessage.parseFrom(holder, joined)));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(joined, holder));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(split, holder));
        assertThat(store(configuration().maxGrpcConversionMemoryFactor(8L), AnyProto.getDescriptor().toProto(), blobFile(), holderFile()).getConverter().toJson(split, holder),
            is(printed(converter, holder, split)));
    }

    @Test
    public void shouldBoundTheJsonOfAnAnyByTheTypesItsContentCanName() {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, AnyProto.getDescriptor().toProto(), blobFile(), holderFile()).getConverter();
        Descriptors.Descriptor holder = converter.getTypeRegistry().find("budget.Holder");
        String blob = "\"type.googleapis.com/budget.Blob\"";
        String any = "\"type.googleapis.com/google.protobuf.Any\"";
        String[] documents = {
            "{\"item\":{\"@type\":" + blob + ",\"data\":\"AAAA\"}}",
            "{\"item\":{\"data\":\"AAAA\",\"@type\":" + blob + "}}",
            "{\"item\":{\"\\u0040type\":" + blob + ",\"data\":\"AAAA\"}}",
            "{\"item\":{\"@type\":" + any + ",\"value\":{\"@type\":" + any + ",\"value\":{\"@type\":" + blob + ",\"data\":\"AAAA\"}}}}",
            "{\"item\":{\"@type\":" + any + ",\"value\":{\"value\":{\"data\":\"AAAA\",\"@type\":" + blob + "},\"@type\":" + any + "}}}",
            "{item:{'@type':'type.googleapis.com/budget.Blob',data:'AAAA'}}"
        };

        for (String document : documents) {
            long bound = converter.costModel().jsonBound(holder, document);
            assertThat(document, bound < Long.MAX_VALUE, is(true));
            assertThat(document, bound >= converter.jsonDecodedSizeEstimate(document, holder), is(true));
            assertThat(converter.toProtobuf(document, holder), is(parsed(converter, holder, document)));
        }
        // without the files the type registry was built from, the types an Any can name are not known
        assertThat(new GrpcJsonMessageConverter(converter.getTypeRegistry()).costModel().jsonBound(holder, documents[0]), is(Long.MAX_VALUE));
    }

    @Test
    public void shouldReportALimitSetByTheHeapWithItsRemedyAndWithoutItsSize() {
        GrpcConversionLimitException heap = GrpcConversionLimitException.exceeded("decoded size of gRPC message", 123456, "bytes", GrpcConversionBudget.MEMORY_HEAP_SHARE);
        assertThat(heap.getMessage(), is("decoded size of gRPC message exceeded the limit set by one-eighth of the maximum heap; raise the JVM maximum heap (-Xmx)"));
        assertThat(heap.limitDetail(), is("maximum of 123456 bytes"));

        GrpcConversionLimitException property = GrpcConversionLimitException.exceeded("decoded size of gRPC message", 123456, "bytes", GrpcConversionBudget.MEMORY_FACTOR_PROPERTY);
        assertThat(property.getMessage(), is("decoded size of gRPC message exceeded maximum of 123456 bytes, set by maxGrpcConversionMemoryFactor"));
        assertThat(property.limitDetail(), is((String) null));
    }

    @Test
    public void shouldChargeTheCopyThePrinterEscapesATypeUrlInto() throws IOException {
        Configuration tight = configuration().maxGrpcConversionMemoryFactor(8L);
        GrpcJsonMessageConverter converter = store(tight, AnyProto.getDescriptor().toProto(), blobFile()).getConverter();
        Descriptors.Descriptor any = converter.getTypeRegistry().find("google.protobuf.Any");
        byte[] plain = typeUrl(any, "a".repeat(2000) + "/budget.Blob");
        byte[] escaped = typeUrl(any, "\u0001".repeat(2000) + "/budget.Blob");
        byte[] wideAndEscaped = typeUrl(any, "\u4e2d" + "\u0001".repeat(2000) + "/budget.Blob");

        // the printer escapes each control character as six, into a writer with spare room, then copies it
        assertThat(converter.decodedSizeEstimate(escaped, any) >= 3L * 6 * 2000, is(true));
        assertThat(converter.decodedSizeEstimate(wideAndEscaped, any) >= 2L * 3 * 6 * 2000, is(true));
        assertThat(converter.toJson(plain, any), is(printed(converter, any, plain)));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(escaped, any));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(wideAndEscaped, any));

        // the same string in an ordinary field is printed without such a copy
        GrpcJsonMessageConverter texts = store(tight, textFile()).getConverter();
        Descriptors.Descriptor text = texts.getTypeRegistry().find("budget.Text");
        for (String value : new String[]{"a".repeat(2000), "\u0001".repeat(2000), "\u4e2d" + "\u0001".repeat(2000), "\u4e2d".repeat(700)}) {
            byte[] message = text(value);
            assertThat(texts.decodedSizeEstimate(message, text) < 3L * 6 * 2000, is(true));
            assertThat(texts.costModel().protobufBound(text, message.length), greaterThanOrEqualTo(texts.decodedSizeEstimate(message, text)));
            assertThat(texts.toJson(message, text), is(printed(texts, text, message)));
        }

        // the base64 of bytes, with the builder it is encoded in
        GrpcJsonMessageConverter blobs = store(tight, blobFile()).getConverter();
        Descriptors.Descriptor blob = blobs.getTypeRegistry().find("budget.Blob");
        byte[] data = blob(new byte[2000]);
        assertThat(blobs.decodedSizeEstimate(data, blob) >= 2000 + 2L * 4 * 2000 / 3, is(true));
        assertThat(blobs.costModel().protobufBound(blob, data.length), greaterThanOrEqualTo(blobs.decodedSizeEstimate(data, blob)));
    }

    @Test
    public void shouldChargeTheCopyThePrinterEscapesTheJoinedPathsOfAFieldMaskInto() throws IOException {
        Configuration tight = configuration().maxGrpcConversionMemoryFactor(16L);
        GrpcJsonMessageConverter converter = store(tight, com.google.protobuf.FieldMaskProto.getDescriptor().toProto()).getConverter();
        Descriptors.Descriptor mask = converter.getTypeRegistry().find("google.protobuf.FieldMask");
        com.google.protobuf.FieldMask.Builder plain = com.google.protobuf.FieldMask.newBuilder();
        com.google.protobuf.FieldMask.Builder escaped = com.google.protobuf.FieldMask.newBuilder();
        for (int i = 0; i < 100; i++) {
            plain.addPaths("a".repeat(20));
            escaped.addPaths("<".repeat(20));
        }
        byte[] plainBytes = plain.build().toByteArray();
        byte[] escapedBytes = escaped.build().toByteArray();

        assertThat(converter.decodedSizeEstimate(escapedBytes, mask) >= 3L * 6 * 2000, is(true));
        assertThat(converter.costModel().protobufBound(mask, escapedBytes.length), greaterThanOrEqualTo(converter.decodedSizeEstimate(escapedBytes, mask)));
        assertThat(converter.toJson(plainBytes, mask), is(printed(converter, mask, plainBytes)));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(escapedBytes, mask));
    }

    @Test
    public void shouldChargeTheCopyTheReaderMakesOfTheLargestString() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, textFile()).getConverter();
        Descriptors.Descriptor text = converter.getTypeRegistry().find("budget.Text");
        String narrow = "{\"text\":\"" + "a".repeat(2000) + "\"}";
        String wide = "{\"text\":\"" + "\u4e2d".repeat(2000) + "\"}";

        // the reader builds the string, with spare room, then copies it, two bytes for each character of one above one byte
        long narrowEstimate = converter.jsonDecodedSizeEstimate(narrow, text);
        long wideEstimate = converter.jsonDecodedSizeEstimate(wide, text);
        assertThat(narrowEstimate >= 4L * 2000 + 3L * 2000, is(true));
        assertThat(wideEstimate >= 4L * 2000 + 6L * 2000, is(true));
        for (String json : new String[]{narrow, wide}) {
            assertThat(converter.costModel().jsonBound(text, json), greaterThanOrEqualTo(converter.jsonDecodedSizeEstimate(json, text)));
            assertThat(converter.toProtobuf(json, text), is(parsed(converter, text, json)));
        }
    }

    @Test
    public void shouldFindTheExhaustionAParserReportsAsAParseError() {
        OutOfMemoryError memory = new OutOfMemoryError();
        StackOverflowError stack = new StackOverflowError();
        Exception wrapped = new com.google.protobuf.InvalidProtocolBufferException(new com.google.gson.JsonParseException("failed", memory));
        Exception deeper = new RuntimeException(new IOException(new com.google.gson.JsonParseException("failed", stack)));
        RuntimeException looped = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", looped);
        looped.initCause(second);

        assertThat(GrpcJsonMessageConverter.exhaustion(wrapped), is(memory));
        assertThat(GrpcJsonMessageConverter.exhaustion(deeper), is(stack));
        assertThat(GrpcJsonMessageConverter.exhaustion(new IOException(new IllegalStateException())) == null, is(true));
        assertThat(GrpcJsonMessageConverter.exhaustion(looped) == null, is(true));
    }

    @Test
    public void shouldBoundCompactJsonOfListsAndStructsNestedInEachOther() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        GrpcConversionCostModel model = converter.costModel();
        for (String kind : new String[]{"list", "struct", "mixed"}) {
            StringBuilder chain = new StringBuilder();
            for (int level = 0; level < 40; level++) {
                boolean list = kind.equals("list") || (kind.equals("mixed") && level % 2 == 0);
                chain.append(list ? "[" : "{a:");
            }
            chain.append("true");
            for (int level = 39; level >= 0; level--) {
                boolean list = kind.equals("list") || (kind.equals("mixed") && level % 2 == 0);
                chain.append(list ? "]" : "}");
            }
            StringBuilder chains = new StringBuilder("[");
            for (int i = 0; i < 20; i++) {
                chains.append(i > 0 ? "," : "").append(chain);
            }
            String list = chains.append(']').toString();
            Object[][] cases = {
                {com.google.protobuf.ListValue.getDescriptor(), list},
                {com.google.protobuf.Value.getDescriptor(), list},
                {com.google.protobuf.Value.getDescriptor(), chain.toString()},
                {com.google.protobuf.Struct.getDescriptor(), "{a:" + chain + "}"}
            };
            for (Object[] testCase : cases) {
                Descriptors.Descriptor type = (Descriptors.Descriptor) testCase[0];
                String json = (String) testCase[1];
                assertThat(kind + " " + type.getFullName(), model.jsonBound(type, json), greaterThanOrEqualTo(converter.jsonDecodedSizeEstimate(json, type)));
                assertThat(kind + " " + type.getFullName(), model.jsonBound(type, json.length()), greaterThanOrEqualTo(converter.jsonDecodedSizeEstimate(json, type)));
            }
        }
    }

    @Test
    public void shouldBoundTheShortestJsonOfAMessageThatIsNotWrittenAsAnObject() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        GrpcConversionCostModel model = new GrpcConversionCostModel();
        Object[][] cases = {
            {com.google.protobuf.Int32Value.getDescriptor(), "5"},
            {com.google.protobuf.StringValue.getDescriptor(), "\"a\""},
            {com.google.protobuf.BoolValue.getDescriptor(), "true"},
            {com.google.protobuf.Duration.getDescriptor(), "\"1s\""},
            {com.google.protobuf.Value.getDescriptor(), "1"},
            {com.google.protobuf.Value.getDescriptor(), "[]"},
            {com.google.protobuf.Struct.getDescriptor(), "{}"},
            {com.google.protobuf.ListValue.getDescriptor(), "[1]"}
        };
        for (Object[] testCase : cases) {
            Descriptors.Descriptor type = (Descriptors.Descriptor) testCase[0];
            String json = (String) testCase[1];
            assertThat(type.getFullName() + " " + json, model.jsonBound(type, json.length()), greaterThanOrEqualTo(converter.jsonDecodedSizeEstimate(json, type)));
        }
    }

    @Test
    public void shouldPrintWithoutCheckingOnlyJsonThatCannotPassItsLimit() throws IOException {
        GrpcJsonMessageConverter named = store(CONFIGURATION, namedFile()).getConverter();
        Descriptors.Descriptor namedType = named.getTypeRegistry().find("budget.Named");
        GrpcJsonMessageConverter node = store(CONFIGURATION, nodeFile()).getConverter();
        Descriptors.Descriptor nodeType = node.getTypeRegistry().find("budget.Node");
        GrpcJsonMessageConverter flags = store(CONFIGURATION, enumFile()).getConverter();
        Descriptors.Descriptor flagsType = flags.getTypeRegistry().find("budget.Flags");
        ByteArrayOutputStream element = new ByteArrayOutputStream();
        CodedOutputStream elementOut = CodedOutputStream.newInstance(element);
        elementOut.writeInt32(1, 1);
        elementOut.flush();
        ByteArrayOutputStream elements = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(elements);
        for (int i = 0; i < 20; i++) {
            out.writeByteArray(2, element.toByteArray());
        }
        out.flush();
        int[] values = new int[50];
        for (int i = 0; i < values.length; i++) {
            values[i] = i % 2;
        }

        Object[][] cases = {
            {named, namedType, elements.toByteArray()},
            {node, nodeType, nested(1, repeatedEmpty(2, 5), 90)},
            {node, nodeType, nested(2, new byte[0], 99)},
            {flags, flagsType, packedEnum(values)},
            {flags, flagsType, new byte[0]}
        };
        for (Object[] each : cases) {
            GrpcJsonMessageConverter converter = (GrpcJsonMessageConverter) each[0];
            Descriptors.Descriptor type = (Descriptors.Descriptor) each[1];
            byte[] bytes = (byte[]) each[2];
            String json = printed(converter, type, bytes);
            assertThat(type.getFullName(), json.length() <= (bytes.length + 1L) * converter.costModel().printedJsonPerByte(type), is(true));
            assertThat(converter.toJson(bytes, type), is(json));
        }
    }

    @Test
    public void shouldShareTheBudgetOfEverySmallMessageUntilItsSettingsChange() {
        GrpcConversionBudget small = GrpcConversionBudget.forMessage(10, CONFIGURATION);
        GrpcConversionBudget floor = GrpcConversionBudget.forMessage(1024, CONFIGURATION);
        assertThat(floor.memoryLimit(), is(small.memoryLimit()));
        assertThat(floor.jsonLimit(), is(small.jsonLimit()));
        assertThat(GrpcConversionBudget.forMessage(1025, CONFIGURATION).memoryLimit(), is(1025L * GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR));

        GrpcConversionBudget lowered = GrpcConversionBudget.forMessage(10, configuration().maxGrpcConversionMemoryFactor(3L));
        assertThat(lowered.memoryLimit(), is(3L * 1024));
        assertThat(GrpcConversionBudget.forMessage(10, CONFIGURATION).memoryLimit(), is(1024L * GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR));
    }

    @Test
    public void shouldCapTheLimitsAtAShareOfTheHeap() {
        long heap = 64L * 1024 * 1024;
        GrpcConversionBudget capped = new GrpcConversionBudget(4 * 1024 * 1024, 4 * 1024 * 1024, 64, 32, heap);
        assertThat(capped.memoryLimit(), is(heap / 8));
        assertThat(capped.memoryLimitSource(), is("one-eighth of the maximum heap"));
        assertThat(capped.jsonLimit(), is(heap / 16));
        assertThat(capped.jsonLimitSource(), is("one-sixteenth of the maximum heap"));
        assertThat(capped.inFlightLimit(), is(heap / 4));

        GrpcConversionBudget uncapped = new GrpcConversionBudget(10_000, 64 * 1024, 64, 32, heap);
        assertThat(uncapped.memoryLimit(), is(640_000L));
        assertThat(uncapped.memoryLimitSource(), is("maxGrpcConversionMemoryFactor"));
        assertThat(uncapped.jsonLimitSource(), is("maxGrpcConversionJsonFactor"));
    }

    @Test
    public void shouldSizeJsonNoLargerThanTheLargestMessage() {
        Configuration small = configuration().maxGrpcMessageSize(4096);
        // the longest JSON a message of maxGrpcMessageSize may print as is 32 times that size
        long longestJson = 4096L * GrpcConversionBudget.DEFAULT_MAX_JSON_FACTOR;
        assertThat(GrpcConversionBudget.forJson(10 * longestJson, small).memoryLimit(), is(longestJson * GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR));
        assertThat(GrpcConversionBudget.forJson(longestJson / 2, small).memoryLimit(), is(longestJson / 2 * GrpcConversionBudget.DEFAULT_MAX_MEMORY_FACTOR));
    }

    @Test
    public void shouldRefuseConversionsInProgressOverTheirShareOfTheHeap() {
        long before = GrpcConversionReservation.inFlight();
        GrpcConversionBudget budget = new GrpcConversionBudget(10, 64 * 1024, 64, 32, 4 * (before + 1000));
        try (GrpcConversionReservation first = new GrpcConversionReservation(budget);
             GrpcConversionReservation second = new GrpcConversionReservation(budget)) {
            first.reserveAlways(600);

            GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> second.reserveAlways(600));
            assertThat(refused.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
            assertThat(refused.getMessage(), containsString("conversions in progress exceeded the limit set by one-quarter of the maximum heap; raise the JVM maximum heap (-Xmx)"));
            assertThat(refused.getMessage(), not(containsString(String.valueOf(budget.inFlightLimit()))));
            assertThat(refused.limitDetail(), is("maximum of " + budget.inFlightLimit() + " bytes"));

            first.close();
            assertThat(second.reserveAlways(600), is(600L));
        }
        assertThat(GrpcConversionReservation.inFlight(), is(before));
    }

    @Test
    public void shouldShareOneJsonBudgetAcrossTheMessagesOfABody() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, nodeFile()).getConverter();
        Descriptors.Descriptor node = converter.getTypeRegistry().find("budget.Node");
        byte[] message = nested(1, repeatedEmpty(2, 10), 40);
        String one = converter.toJson(message, node);
        assertThat(one.length() < GrpcConversionBudget.forMessage(message.length, CONFIGURATION).jsonLimit(), is(true));

        java.util.List<byte[]> few = java.util.List.of(message, message);
        assertThat(converter.toJson(few, node), is("[" + one + "," + one + "]"));
        assertThat(converter.toJson(java.util.List.of(), node), is("[]"));
        assertThat(converter.toJson(java.util.List.of(message), node), is(one));

        java.util.List<byte[]> many = java.util.Collections.nCopies(60, message);
        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(many, node));
        long bodySize = 60L * (message.length + 5);
        assertThat(refused.getMessage(), containsString("JSON of gRPC message exceeded maximum of " + 32 * bodySize + " characters"));
        assertThat(refused.getMessage(), containsString("for all the messages of one body"));
    }

    @Test
    public void shouldChargeTheContentOfAnAnyOfAnotherShape() {
        Configuration configuration = configuration().maxGrpcConversionMemoryFactor(16L);
        GrpcJsonMessageConverter converter = store(configuration, extendedAnyFile(), blobFile()).getConverter();
        Descriptors.Descriptor any = converter.getTypeRegistry().find("google.protobuf.Any");
        Descriptors.Descriptor blob = converter.getTypeRegistry().find("budget.Blob");
        ByteString payload = DynamicMessage.newBuilder(blob).setField(blob.findFieldByName("data"), ByteString.copyFrom(new byte[8 * 1024])).build().toByteString();

        byte[] few = nestedAny(any, payload, "budget.Blob", 2);
        assertThat(converter.toJson(few, any), is(printed(converter, any, few)));

        byte[] many = nestedAny(any, payload, "budget.Blob", 30);
        assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(many, any));
    }

    @Test
    public void shouldChargeEachUnknownFieldWhatProtobufKeepsForIt() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int number = 16; number < 2016; number++) {
            out.writeInt32(number, 1);
        }
        out.flush();
        byte[] unknown = bytes.toByteArray();

        // each unknown field is three bytes here, and is kept with a map entry and a list of its own
        GrpcJsonMessageConverter strict = store(configuration().maxGrpcConversionMemoryFactor(40L), blobFile()).getConverter();
        Descriptors.Descriptor strictBlob = strict.getTypeRegistry().find("budget.Blob");
        assertThrows(GrpcConversionLimitException.class, () -> strict.toJson(unknown, strictBlob));

        GrpcJsonMessageConverter converter = store(CONFIGURATION, blobFile()).getConverter();
        Descriptors.Descriptor blob = converter.getTypeRegistry().find("budget.Blob");
        assertThat(converter.toJson(unknown, blob), is(printed(converter, blob, unknown)));
    }

    @Test
    public void shouldAllowTheJsonOfEnumsWithLongNames() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, enumFile()).getConverter();
        Descriptors.Descriptor flags = converter.getTypeRegistry().find("budget.Flags");
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        CodedOutputStream packedOut = CodedOutputStream.newInstance(packed);
        for (int i = 0; i < 2000; i++) {
            packedOut.writeEnumNoTag(i % 2);
        }
        packedOut.flush();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeByteArray(1, packed.toByteArray());
        out.flush();
        byte[] message = bytes.toByteArray();

        // each one-byte element prints as a name of 60 characters, more than the JSON factor allows
        assertThat(converter.toJson(message, flags), is(printed(converter, flags, message)));
    }

    @Test
    public void shouldChargeEachDistinctNumberAnOpenEnumDeclaresNoValueFor() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, enumFile()).getConverter();
        Descriptors.Descriptor flags = converter.getTypeRegistry().find("budget.Flags");
        int count = 2000;
        int[] distinct = new int[count];
        int[] same = new int[count];
        for (int i = 0; i < count; i++) {
            distinct[i] = 16384 + i;
            same[i] = 16384;
        }
        byte[] distinctBytes = packedEnum(distinct);
        byte[] sameBytes = packedEnum(same);

        // protobuf keeps a value descriptor for each distinct number, and only one for a number repeated
        long estimate = converter.decodedSizeEstimate(distinctBytes, flags);
        assertThat(estimate >= count * GrpcConversionCostModel.UNKNOWN_ENUM_VALUE, is(true));
        assertThat(converter.decodedSizeEstimate(sameBytes, flags) < count * 2 * GrpcConversionCostModel.VALUE, is(true));
        assertThat(new GrpcConversionCostModel().protobufBound(flags, distinctBytes.length) >= estimate, is(true));

        GrpcConversionLimitException refused = assertThrows(GrpcConversionLimitException.class, () -> converter.toJson(distinctBytes, flags));
        assertThat(refused.getMessage(), containsString("decoded size of gRPC message exceeded maximum"));
        assertThat(converter.toJson(sameBytes, flags), is(printed(converter, flags, sameBytes)));
    }

    @Test
    public void shouldChargeEachDistinctNumberAnOpenEnumDeclaresNoValueForInJson() {
        // each number is six characters of JSON here, so a factor of 32 separates distinct from repeated ones
        GrpcJsonMessageConverter converter = store(configuration().maxGrpcConversionMemoryFactor(32L), enumFile()).getConverter();
        Descriptors.Descriptor flags = converter.getTypeRegistry().find("budget.Flags");
        StringBuilder numbers = new StringBuilder("{\"values\":[");
        StringBuilder strings = new StringBuilder("{\"values\":[");
        StringBuilder repeated = new StringBuilder("{\"values\":[");
        for (int i = 0; i < 2000; i++) {
            String separator = i > 0 ? "," : "";
            numbers.append(separator).append(16384 + i);
            strings.append(separator).append('"').append(16384 + i).append('"');
            repeated.append(separator).append(16384);
        }
        String numbersJson = numbers.append("]}").toString();
        String stringsJson = strings.append("]}").toString();
        String repeatedJson = repeated.append("]}").toString();

        long estimate = converter.jsonDecodedSizeEstimate(numbersJson, flags);
        assertThat(estimate >= 2000 * GrpcConversionCostModel.UNKNOWN_ENUM_VALUE, is(true));
        assertThat(new GrpcConversionCostModel().jsonBound(flags, numbersJson.length()) >= estimate, is(true));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toProtobuf(numbersJson, flags));
        assertThrows(GrpcConversionLimitException.class, () -> converter.toProtobuf(stringsJson, flags));
        assertThat(converter.toProtobuf(repeatedJson, flags), is(parsed(converter, flags, repeatedJson)));
    }

    @Test
    public void shouldChargeTheNumbersAClosedEnumDeclaresNoValueForAsOneUnknownField() throws IOException {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, closedEnumFile()).getConverter();
        Descriptors.Descriptor flags = converter.getTypeRegistry().find("closed.Flags");
        int[] distinct = new int[2000];
        for (int i = 0; i < distinct.length; i++) {
            distinct[i] = 16384 + i;
        }
        byte[] bytes = packedEnum(distinct);

        // decoding keeps them in one unknown field of the message, not a value descriptor each
        assertThat(converter.decodedSizeEstimate(bytes, flags), is(GrpcConversionCostModel.weight(flags)
            + GrpcConversionCostModel.FIELD_SET + GrpcConversionCostModel.REPEATED_FIELD
            + distinct.length * GrpcConversionCostModel.VALUE + GrpcConversionCostModel.UNKNOWN_FIELD));
        assertThat(converter.decodedSizeEstimate(packedEnum(new int[]{5}), flags), is(GrpcConversionCostModel.weight(flags)
            + GrpcConversionCostModel.FIELD_SET + GrpcConversionCostModel.REPEATED_FIELD
            + GrpcConversionCostModel.VALUE + GrpcConversionCostModel.UNKNOWN_FIELD));
        assertThat(converter.toJson(bytes, flags), is(printed(converter, flags, bytes)));
        // the bound a message is converted by without a scan covers that unknown field, however short the message
        for (byte[] message : new byte[][]{bytes, packedEnum(new int[]{5}), packedEnum(new int[]{5, 6, 7})}) {
            assertThat(message.length + " bytes", converter.costModel().protobufBound(flags, message.length), greaterThanOrEqualTo(converter.decodedSizeEstimate(message, flags)));
        }
    }

    @Test
    public void shouldLeaveTheErrorForAMessageProtobufCannotReadUnchanged() {
        GrpcJsonMessageConverter converter = store(CONFIGURATION, wideFile()).getConverter();
        Descriptors.Descriptor wide = converter.getTypeRegistry().find("budget.Wide");

        GrpcException failed = assertThrows(GrpcException.class, () -> converter.toJson(new byte[]{(byte) 0x8A, 0x3E, 0x05}, wide));

        assertThat(failed.getMessage(), is("Failed to convert protobuf to JSON"));
        assertThat(failed.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.INTERNAL));
    }

    // ------------------------------------------------------------------ fixtures

    private static GrpcProtoDescriptorStore store(Configuration configuration, FileDescriptorProto... files) {
        GrpcProtoDescriptorStore store = new GrpcProtoDescriptorStore(new MockServerLogger(GrpcConversionBudgetTest.class), configuration);
        FileDescriptorSet.Builder set = FileDescriptorSet.newBuilder();
        for (FileDescriptorProto file : files) {
            set.addFile(file);
        }
        store.loadDescriptorSet(set.build().toByteArray());
        return store;
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type, FieldDescriptorProto.Label label, String typeName) {
        FieldDescriptorProto.Builder field = FieldDescriptorProto.newBuilder().setName(name).setNumber(number).setType(type).setLabel(label);
        if (typeName != null) {
            field.setTypeName(typeName);
        }
        return field.build();
    }

    private static FileDescriptorProto file(String name, DescriptorProto... messages) {
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder().setName(name).setPackage("budget").setSyntax("proto3");
        for (DescriptorProto message : messages) {
            file.addMessageType(message);
        }
        return file.build();
    }

    private static FileDescriptorProto wideFile() {
        DescriptorProto.Builder wide = DescriptorProto.newBuilder().setName("Wide");
        for (int i = 0; i < OPTIONAL_FIELDS; i++) {
            wide.addField(field("f" + i, i + 1, TYPE_INT32, LABEL_OPTIONAL, null).toBuilder().setOneofIndex(i).setProto3Optional(true));
            wide.addOneofDecl(OneofDescriptorProto.newBuilder().setName("_f" + i));
        }
        wide.addField(field("items", 1001, TYPE_MESSAGE, LABEL_REPEATED, ".budget.Wide"));
        return file("wide.proto", wide.build());
    }

    private static FileDescriptorProto nodeFile() {
        return file("node.proto", DescriptorProto.newBuilder().setName("Node")
            .addField(field("child", 1, TYPE_MESSAGE, LABEL_OPTIONAL, ".budget.Node"))
            .addField(field("items", 2, TYPE_MESSAGE, LABEL_REPEATED, ".budget.Node"))
            .build());
    }

    private static FileDescriptorProto namedFile() {
        return file("named.proto", DescriptorProto.newBuilder().setName("Named")
            .addField(field("x".repeat(200), 1, TYPE_INT32, LABEL_OPTIONAL, null))
            .addField(field("items", 2, TYPE_MESSAGE, LABEL_REPEATED, ".budget.Named"))
            .build());
    }

    private static FileDescriptorProto textFile() {
        return file("text.proto", DescriptorProto.newBuilder().setName("Text")
            .addField(field("text", 1, TYPE_STRING, LABEL_OPTIONAL, null))
            .build());
    }

    private static byte[] text(String value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeString(1, value);
        out.flush();
        return bytes.toByteArray();
    }

    private static byte[] blob(byte[] value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeByteArray(1, value);
        out.flush();
        return bytes.toByteArray();
    }

    private static FileDescriptorProto blobFile() {
        return file("blob.proto", DescriptorProto.newBuilder().setName("Blob")
            .addField(field("data", 1, TYPE_BYTES, LABEL_OPTIONAL, null))
            .build());
    }

    /**
     * {@code google.protobuf.Any} with a field of its own besides the type URL and the value, which the JSON
     * printer still prints from the two.
     */
    private static FileDescriptorProto extendedAnyFile() {
        return FileDescriptorProto.newBuilder().setName("google/protobuf/any.proto").setPackage("google.protobuf").setSyntax("proto3")
            .addMessageType(DescriptorProto.newBuilder().setName("Any")
                .addField(field("type_url", 1, TYPE_STRING, LABEL_OPTIONAL, null))
                .addField(field("value", 2, TYPE_BYTES, LABEL_OPTIONAL, null))
                .addField(field("note", 3, TYPE_STRING, LABEL_OPTIONAL, null)))
            .build();
    }

    private static FileDescriptorProto enumFile() {
        return file("flags.proto", DescriptorProto.newBuilder().setName("Flags")
            .addField(field("values", 1, TYPE_ENUM, LABEL_REPEATED, ".budget.Flag"))
            .build()).toBuilder()
            .addEnumType(com.google.protobuf.DescriptorProtos.EnumDescriptorProto.newBuilder().setName("Flag")
                .addValue(com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto.newBuilder().setName("F".repeat(60)).setNumber(0))
                .addValue(com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto.newBuilder().setName("G".repeat(60)).setNumber(1)))
            .build();
    }

    /**
     * The enum of {@link #enumFile()} in a proto2 file, where enums are closed.
     */
    private static FileDescriptorProto closedEnumFile() {
        return enumFile().toBuilder().setName("closed.proto").setPackage("closed").clearSyntax()
            .setMessageType(0, DescriptorProto.newBuilder().setName("Flags")
                .addField(field("values", 1, TYPE_ENUM, LABEL_REPEATED, ".closed.Flag")))
            .build();
    }

    private static FileDescriptorProto holderFile() {
        return file("holder.proto", DescriptorProto.newBuilder().setName("Holder")
            .addField(field("item", 1, TYPE_MESSAGE, LABEL_OPTIONAL, ".google.protobuf.Any"))
            .build()).toBuilder().addDependency("google/protobuf/any.proto").build();
    }

    private static byte[] packedEnum(int[] values) throws IOException {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        CodedOutputStream packedOut = CodedOutputStream.newInstance(packed);
        for (int value : values) {
            packedOut.writeEnumNoTag(value);
        }
        packedOut.flush();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        out.writeByteArray(1, packed.toByteArray());
        out.flush();
        return bytes.toByteArray();
    }

    private static byte[] repeatedEmpty(int fieldNumber, int count) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int i = 0; i < count; i++) {
            out.writeByteArray(fieldNumber, new byte[0]);
        }
        out.flush();
        return bytes.toByteArray();
    }

    private static byte[] nested(int fieldNumber, byte[] innermost, int depth) throws IOException {
        byte[] message = innermost;
        for (int i = 0; i < depth; i++) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            CodedOutputStream out = CodedOutputStream.newInstance(bytes);
            out.writeByteArray(fieldNumber, message);
            out.flush();
            message = bytes.toByteArray();
        }
        return message;
    }

    private static byte[] wideWithValues(Descriptors.Descriptor wide, int elements) {
        DynamicMessage.Builder outer = DynamicMessage.newBuilder(wide);
        for (int i = 0; i < elements; i++) {
            DynamicMessage.Builder element = DynamicMessage.newBuilder(wide);
            for (int f = 0; f < 10; f++) {
                element.setField(wide.findFieldByName("f" + ((i + f * 7) % OPTIONAL_FIELDS)), i * 31 + f);
            }
            outer.addRepeatedField(wide.findFieldByName("items"), element.build());
        }
        return outer.build().toByteArray();
    }

    private static byte[] nestedAny(Descriptors.Descriptor any, ByteString innermost, String innermostType, int depth) {
        ByteString value = innermost;
        String typeUrl = "type.googleapis.com/" + innermostType;
        for (int i = 0; i < depth; i++) {
            value = DynamicMessage.newBuilder(any)
                .setField(any.findFieldByName("type_url"), typeUrl)
                .setField(any.findFieldByName("value"), value)
                .build().toByteString();
            typeUrl = "type.googleapis.com/google.protobuf.Any";
        }
        return value.toByteArray();
    }

    private static byte[] typeUrl(Descriptors.Descriptor any, String typeUrl) {
        return DynamicMessage.newBuilder(any).setField(any.findFieldByName("type_url"), typeUrl).build().toByteArray();
    }

    private static String printed(GrpcJsonMessageConverter converter, Descriptors.Descriptor type, byte[] bytes) {
        try {
            return JsonFormat.printer().usingTypeRegistry(converter.getTypeRegistry()).print(DynamicMessage.parseFrom(type, bytes));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] parsed(GrpcJsonMessageConverter converter, Descriptors.Descriptor type, String json) {
        try {
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(type);
            JsonFormat.parser().ignoringUnknownFields().usingTypeRegistry(converter.getTypeRegistry()).merge(json, builder);
            return builder.build().toByteArray();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
