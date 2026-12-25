package org.mockserver.grpc;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.TypeRegistry;
import com.google.protobuf.util.JsonFormat;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.examples.BoundedExampleWriter;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.slf4j.event.Level;

import java.io.IOException;
import java.util.Collection;
import java.util.List;

import static org.mockserver.grpc.GrpcConversionCostModel.*;

/**
 * Converts gRPC messages between protobuf and protobuf-JSON, within a {@link GrpcConversionBudget} per message,
 * and one per body of several messages.
 * <p>
 * The JSON is printed exactly as {@code JsonFormat.printer()} prints it, indentation included, because it is
 * what expectations match and what the event log, the dashboard and verifications show.
 * <p>
 * A message over its budget is refused with {@link GrpcConversionLimitException} before it is decoded, or as
 * soon as its JSON reaches the limit, as is a conversion that would take the conversions in progress past
 * their share of the heap; a {@link StackOverflowError} or {@link OutOfMemoryError} during a
 * conversion is reported the same way, so no conversion failure escapes as an {@link Error}.
 */
public class GrpcJsonMessageConverter {

    private final TypeRegistry typeRegistry;
    private final JsonFormat.Printer jsonPrinter;
    private final JsonFormat.Parser jsonParser;
    private final Configuration configuration;
    private final MockServerLogger mockServerLogger;
    private final GrpcConversionCostModel costModel;

    public GrpcJsonMessageConverter(TypeRegistry typeRegistry) {
        this(typeRegistry, null, null);
    }

    public GrpcJsonMessageConverter(TypeRegistry typeRegistry, Configuration configuration, MockServerLogger mockServerLogger) {
        this(typeRegistry, null, configuration, mockServerLogger);
    }

    /**
     * @param registeredFiles  the files whose message types {@code typeRegistry} was built from, so the types an
     *                         {@code Any} can name are known, or {@code null} if they are not
     * @param configuration    the server's configuration the budget is read from on each conversion, or
     *                         {@code null} for the static properties
     * @param mockServerLogger where a refused conversion is logged, or {@code null} for a default logger
     */
    public GrpcJsonMessageConverter(TypeRegistry typeRegistry, Collection<Descriptors.FileDescriptor> registeredFiles, Configuration configuration, MockServerLogger mockServerLogger) {
        this.typeRegistry = typeRegistry;
        this.costModel = new GrpcConversionCostModel(registeredFiles);
        this.jsonPrinter = JsonFormat.printer().usingTypeRegistry(typeRegistry);
        this.jsonParser = JsonFormat.parser().ignoringUnknownFields().usingTypeRegistry(typeRegistry);
        this.configuration = configuration;
        this.mockServerLogger = mockServerLogger != null ? mockServerLogger : new MockServerLogger(GrpcJsonMessageConverter.class);
    }

    public String toJson(byte[] protobufBytes, Descriptors.Descriptor messageDescriptor) {
        GrpcConversionCostModel.Reach reach = costModel.reach(messageDescriptor);
        GrpcConversionBudget budget = GrpcConversionBudget.forMessage(protobufBytes.length, configuration)
            .withJsonFactorOfAtLeast(costModel.enumJsonPerByte(reach));
        try {
            if (costModel.fitsUnchecked(reach, protobufBytes.length, budget)) {
                return jsonPrinter.print(DynamicMessage.parseFrom(messageDescriptor, protobufBytes));
            }
            try (BoundedJson json = new BoundedJson(budget)) {
                json.limitTo(budget.jsonLimit(), budget.jsonLimit(), budget.jsonLimitSource());
                printInto(protobufBytes, messageDescriptor, budget, budget.jsonLimit(), budget.jsonLimit(), budget.jsonLimitSource(), json);
                return json.toString();
            }
        } catch (GrpcConversionLimitException e) {
            throw refused(messageDescriptor, protobufBytes.length, "protobuf", e);
        } catch (IOException e) {
            Error exhaustion = exhaustion(e);
            if (exhaustion != null) {
                throw refused(messageDescriptor, protobufBytes.length, "protobuf", exhausted(exhaustion));
            }
            throw new GrpcException("Failed to convert protobuf to JSON", e);
        } catch (StackOverflowError | OutOfMemoryError e) {
            throw refused(messageDescriptor, protobufBytes.length, "protobuf", exhausted(e));
        }
    }

    /**
     * Converts like {@link #toJson(byte[], Descriptors.Descriptor)}, but throws
     * {@link GeneratedExampleTooLargeException} as soon as the JSON would pass {@code maxCharacters},
     * so pretty-print indentation cannot grow the output past that limit.
     */
    public String toJson(byte[] protobufBytes, Descriptors.Descriptor messageDescriptor, long maxCharacters) {
        try {
            DynamicMessage message = DynamicMessage.parseFrom(messageDescriptor, protobufBytes);
            BoundedExampleWriter writer = new BoundedExampleWriter(maxCharacters);
            jsonPrinter.appendTo(message, writer);
            return writer.toString();
        } catch (IOException e) {
            throw new GrpcException("Failed to convert protobuf to JSON", e);
        }
    }

    /**
     * The JSON of a body of protobuf {@code messages}: one message is its JSON object, and any other number
     * a JSON array with one element per message, exactly as joining the {@link #toJson(byte[], Descriptors.Descriptor)}
     * of each would be.
     * <p>
     * The messages share one budget for their JSON, sized from the whole body, so a body of many messages
     * produces no more JSON than one message of the same size could; each is still decoded within its own
     * budget, as it is released before the next.
     */
    public String toJson(List<byte[]> messages, Descriptors.Descriptor messageDescriptor) {
        if (messages.size() == 1) {
            return toJson(messages.get(0), messageDescriptor);
        }
        long size = 0;
        for (byte[] message : messages) {
            size += message.length + GrpcConversionBudget.FRAME_PREFIX;
        }
        long enumJsonPerByte = costModel.enumJsonPerByte(messageDescriptor);
        GrpcConversionBudget body = GrpcConversionBudget.forMessage(size, configuration).withJsonFactorOfAtLeast(enumJsonPerByte);
        String bodySource = body.jsonLimitSource() + ", for all the messages of one body";
        try (BoundedJson json = new BoundedJson(body)) {
            json.limitTo(body.jsonLimit(), body.jsonLimit(), bodySource);
            json.append('[');
            for (int i = 0; i < messages.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                byte[] message = messages.get(i);
                GrpcConversionBudget budget = GrpcConversionBudget.forMessage(message.length, configuration).withJsonFactorOfAtLeast(enumJsonPerByte);
                long bodyRoom = body.jsonLimit() - json.length();
                if (budget.jsonLimit() < bodyRoom) {
                    json.limitTo(json.length() + budget.jsonLimit(), budget.jsonLimit(), budget.jsonLimitSource());
                    printInto(message, messageDescriptor, budget, budget.jsonLimit(), budget.jsonLimit(), budget.jsonLimitSource(), json);
                } else {
                    json.limitTo(body.jsonLimit(), body.jsonLimit(), bodySource);
                    printInto(message, messageDescriptor, budget, bodyRoom, body.jsonLimit(), bodySource, json);
                }
            }
            json.limitTo(body.jsonLimit(), body.jsonLimit(), bodySource);
            json.append(']');
            return json.toString();
        } catch (GrpcConversionLimitException e) {
            throw refused(messageDescriptor, size, "protobuf", e);
        } catch (IOException e) {
            throw new GrpcException("Failed to convert protobuf to JSON", e);
        } catch (StackOverflowError | OutOfMemoryError e) {
            throw refused(messageDescriptor, size, "protobuf", exhausted(e));
        }
    }

    /**
     * Checks one message against its budget, decodes it, and prints its JSON into {@code json}, which holds a
     * reservation for its decoded size while it does.
     *
     * @param jsonRoom      the most characters its JSON may add to {@code json}
     * @param shownJsonLimit the limit a refusal reports, {@code jsonRoom} or the limit of its body
     * @param jsonSource     what set that limit
     */
    private void printInto(byte[] protobufBytes, Descriptors.Descriptor messageDescriptor, GrpcConversionBudget budget, long jsonRoom, long shownJsonLimit, String jsonSource, BoundedJson json) throws IOException {
        GrpcConversionReservation reservation = json;
        long decoded;
        DynamicMessage message;
        if (costModel.reachesAny(messageDescriptor)) {
            // an Any's content may hold any character
            json.widen(true);
            GrpcConversionCharge charge = new GrpcConversionCharge(budget, jsonRoom, shownJsonLimit, jsonSource);
            if (GrpcProtobufCostScanner.scanFollowingAny(protobufBytes, messageDescriptor, costModel, typeRegistry, charge)) {
                decoded = reservation.reserve(charge.total());
                message = DynamicMessage.parseFrom(messageDescriptor, protobufBytes);
            } else {
                charge = new GrpcConversionCharge(budget, jsonRoom, shownJsonLimit, jsonSource);
                GrpcProtobufCostScanner.scan(protobufBytes, messageDescriptor, costModel, charge, 0, 0);
                decoded = reservation.reserve(charge.total());
                message = DynamicMessage.parseFrom(messageDescriptor, protobufBytes);
                long scanned = charge.total();
                chargeAnyContent(message, messageDescriptor, 0, charge);
                decoded += reservation.reserve(charge.total() - scanned);
            }
        } else {
            long bound = costModel.protobufBound(messageDescriptor, protobufBytes.length);
            if (bound > budget.memoryLimit() || bound >= budget.scanThreshold()
                || !costModel.indentationCannotExceed(messageDescriptor, protobufBytes.length, jsonRoom)) {
                GrpcConversionCharge charge = new GrpcConversionCharge(budget, jsonRoom, shownJsonLimit, jsonSource);
                GrpcProtobufCostScanner.scan(protobufBytes, messageDescriptor, costModel, charge, 0, 0);
                decoded = reservation.reserve(charge.total());
                json.widen(charge.wideStrings() || costModel.printsWideNames(messageDescriptor));
            } else {
                decoded = reservation.reserve(bound);
                // unscanned, so its strings may hold any character
                json.widen(true);
            }
            message = DynamicMessage.parseFrom(messageDescriptor, protobufBytes);
        }
        jsonPrinter.appendTo(message, json);
        reservation.release(decoded);
    }

    public byte[] toProtobuf(String json, Descriptors.Descriptor messageDescriptor) {
        GrpcConversionBudget budget = GrpcConversionBudget.forJson(json.length(), configuration);
        // made only once there is something large enough to reserve
        GrpcConversionReservation reservation = null;
        try {
            long bound = costModel.jsonBound(messageDescriptor, json);
            long decoded;
            if (bound > budget.memoryLimit() || bound >= budget.scanThreshold()) {
                GrpcConversionCharge charge = new GrpcConversionCharge(budget, Long.MAX_VALUE, Long.MAX_VALUE, budget.jsonLimitSource());
                GrpcJsonCostScanner.scan(json, messageDescriptor, costModel, typeRegistry, charge);
                decoded = charge.total();
            } else {
                decoded = bound;
            }
            if (decoded >= budget.reserveThreshold()) {
                reservation = new GrpcConversionReservation(budget);
                reservation.reserve(decoded);
            }
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(messageDescriptor);
            jsonParser.merge(json, builder);
            DynamicMessage message = builder.build();
            int serializedSize = message.getSerializedSize();
            if (serializedSize > budget.memoryLimit()) {
                throw GrpcConversionLimitException.exceeded("encoded size of gRPC message", budget.memoryLimit(), "bytes", budget.memoryLimitSource());
            }
            if (reservation != null) {
                // the bytes are made while the decoded message is still held
                reservation.reserveAlways(serializedSize);
            } else if (serializedSize >= budget.reserveThreshold()) {
                reservation = new GrpcConversionReservation(budget);
                reservation.reserve(serializedSize);
            }
            return message.toByteArray();
        } catch (GrpcConversionLimitException e) {
            throw refused(messageDescriptor, json.length(), "JSON", e);
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            // the JSON parser reports running out of memory or stack as a parse error
            Error exhaustion = exhaustion(e);
            if (exhaustion != null) {
                throw refused(messageDescriptor, json.length(), "JSON", exhausted(exhaustion));
            }
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            throw new GrpcException("Failed to convert JSON to protobuf", e);
        } catch (StackOverflowError | OutOfMemoryError e) {
            throw refused(messageDescriptor, json.length(), "JSON", exhausted(e));
        } finally {
            if (reservation != null) {
                reservation.close();
            }
        }
    }

    /**
     * The {@code StackOverflowError} or {@code OutOfMemoryError} that caused {@code e}, or {@code null}.
     */
    static Error exhaustion(Throwable e) {
        Throwable cause = e;
        // a cause chain may loop back on itself
        for (int level = 0; cause != null && level < 32; level++, cause = cause.getCause()) {
            if (cause instanceof StackOverflowError || cause instanceof OutOfMemoryError) {
                return (Error) cause;
            }
        }
        return null;
    }

    private static GrpcConversionLimitException exhausted(Error e) {
        return new GrpcConversionLimitException("gRPC message conversion exhausted " + (e instanceof StackOverflowError ? "the stack" : "memory"));
    }

    /**
     * The refusal, logged as every refusal is, of a JSON array of messages of {@code characters} whose
     * conversion exhausted the stack or memory.
     */
    GrpcConversionLimitException refusedArray(Descriptors.Descriptor messageDescriptor, long characters, Error e) {
        return refused(messageDescriptor, characters, "JSON", exhausted(e));
    }

    public TypeRegistry getTypeRegistry() {
        return typeRegistry;
    }

    /**
     * The decoded-size estimate {@link #toJson} compares with its limit, always made in full.
     */
    long decodedSizeEstimate(byte[] protobufBytes, Descriptors.Descriptor messageDescriptor) throws InvalidProtocolBufferException {
        GrpcConversionCharge charge = new GrpcConversionCharge(Long.MAX_VALUE, Long.MAX_VALUE);
        if (costModel.reachesAny(messageDescriptor) && GrpcProtobufCostScanner.scanFollowingAny(protobufBytes, messageDescriptor, costModel, typeRegistry, charge)) {
            return charge.total();
        }
        charge = new GrpcConversionCharge(Long.MAX_VALUE, Long.MAX_VALUE);
        GrpcProtobufCostScanner.scan(protobufBytes, messageDescriptor, costModel, charge, 0, 0);
        if (costModel.reachesAny(messageDescriptor)) {
            chargeAnyContent(DynamicMessage.parseFrom(messageDescriptor, protobufBytes), messageDescriptor, 0, charge);
        }
        return charge.total();
    }

    /**
     * The decoded-size estimate {@link #toProtobuf} compares with its limit, always made in full.
     */
    long jsonDecodedSizeEstimate(String json, Descriptors.Descriptor messageDescriptor) {
        GrpcConversionCharge charge = new GrpcConversionCharge(Long.MAX_VALUE, Long.MAX_VALUE);
        GrpcJsonCostScanner.scan(json, messageDescriptor, costModel, typeRegistry, charge);
        return charge.total();
    }

    GrpcConversionCostModel costModel() {
        return costModel;
    }

    /**
     * The JSON printer decodes each {@code Any}'s value as the type its URL names. This charges what that
     * decoding allocates, after the enclosing message is decoded so the value is the one the printer reads,
     * and counts its nesting on from the {@code Any}'s own depth.
     */
    private void chargeAnyContent(Message message, Descriptors.Descriptor type, int depth, GrpcConversionCharge charge) {
        if (ANY.equals(type.getFullName())) {
            Descriptors.FieldDescriptor typeUrlField = type.findFieldByName("type_url");
            Descriptors.FieldDescriptor valueField = type.findFieldByName("value");
            if (typeUrlField == null || valueField == null
                || typeUrlField.getType() != Descriptors.FieldDescriptor.Type.STRING
                || valueField.getType() != Descriptors.FieldDescriptor.Type.BYTES) {
                return;
            }
            String typeUrl = (String) message.getField(typeUrlField);
            if (typeUrl.isEmpty()) {
                return;
            }
            Descriptors.Descriptor contentType;
            try {
                contentType = typeRegistry.getDescriptorForTypeUrl(typeUrl);
            } catch (InvalidProtocolBufferException e) {
                return;
            }
            if (contentType == null) {
                return;
            }
            GrpcConversionCharge.checkDepth(depth + 1);
            ByteString value = (ByteString) message.getField(valueField);
            charge.add(LENGTH_DELIMITED + 2L * value.size());
            byte[] content = value.toByteArray();
            // the printer writes the content in place of the Any, or one level inside it
            GrpcProtobufCostScanner.scan(content, contentType, costModel, charge, depth + 1, depth);
            if (costModel.reachesAny(contentType)) {
                DynamicMessage contentMessage;
                try {
                    contentMessage = DynamicMessage.parseFrom(contentType, content);
                } catch (InvalidProtocolBufferException e) {
                    // the printer rejects it
                    return;
                }
                chargeAnyContent(contentMessage, contentType, depth + 1, charge);
            }
            return;
        }
        for (Descriptors.FieldDescriptor field : costModel.anyReachingFields(type)) {
            if (field.isRepeated()) {
                int count = message.getRepeatedFieldCount(field);
                for (int i = 0; i < count; i++) {
                    chargeAnyContent((Message) message.getRepeatedField(field, i), field.getMessageType(), depth + 1, charge);
                }
            } else if (message.hasField(field)) {
                chargeAnyContent((Message) message.getField(field), field.getMessageType(), depth + 1, charge);
            }
        }
    }

    private GrpcConversionLimitException refused(Descriptors.Descriptor messageDescriptor, long size, String from, GrpcConversionLimitException e) {
        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.WARN)
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("refused to convert{}gRPC message of{}{}from{}because{}limit{}")
                    .setArguments(messageDescriptor.getFullName(), size, "JSON".equals(from) ? "characters" : "bytes", from,
                        e.getMessage(), e.limitDetail() == null ? "not given" : e.limitDetail())
            );
        }
        return e;
    }

    /**
     * The printer's output, refused once it passes the JSON limit, so pretty-printing cannot grow without
     * bound before the limit is noticed. Once it is large enough to be reserved, it holds a reservation of
     * three bytes for each character, for the builder, its spare capacity and the final copy, or six once
     * it may hold a character above one byte, with whole heap regions for the arrays that take them. It is
     * also the reservation its conversion holds for the decoded size of each message it prints.
     */
    private static final class BoundedJson extends GrpcConversionReservation implements Appendable {
        private final StringBuilder builder = new StringBuilder();
        private long limit;
        private long shownLimit;
        private String source;
        private long reservedCharacters;
        private long bytesPerCharacter = 3;
        private boolean regionsReserved;
        // the longest the JSON can grow to before either check below has anything to do
        private long nextCheck;

        private BoundedJson(GrpcConversionBudget budget) {
            super(budget);
        }

        /**
         * Reserves six bytes for each character from now on, and for those already reserved, once the JSON
         * may hold a character above one byte.
         */
        private void widen(boolean wide) {
            if (wide && bytesPerCharacter == 3) {
                bytesPerCharacter = 6;
                if (reservedCharacters > 0) {
                    reserveAlways(3 * reservedCharacters);
                }
                updateNextCheck();
            }
        }

        /**
         * Refuses the JSON once it is longer than {@code limit}, reporting {@code shownLimit} and
         * {@code source} as the maximum it passed.
         */
        private void limitTo(long limit, long shownLimit, String source) {
            this.limit = limit;
            this.shownLimit = shownLimit;
            this.source = source;
            updateNextCheck();
        }

        private long length() {
            return builder.length();
        }

        private void updateNextCheck() {
            long unreserved = Math.max(reservedCharacters, (threshold() + bytesPerCharacter - 1) / bytesPerCharacter - 1);
            nextCheck = Math.min(limit, unreserved);
        }

        private void makeRoom(int length) {
            long next = (long) builder.length() + length;
            if (next <= nextCheck) {
                return;
            }
            if (next > limit) {
                throw GrpcConversionLimitException.exceeded("JSON of gRPC message", shownLimit, "characters", source);
            }
            if (next > reservedCharacters && bytesPerCharacter * next >= threshold()) {
                long target = Math.max(next, Math.min(2 * reservedCharacters, limit));
                reserveAlways(bytesPerCharacter * (target - reservedCharacters));
                reservedCharacters = target;
                if (!regionsReserved && GrpcConversionBudget.heapTaken(bytesPerCharacter * target) > bytesPerCharacter * target) {
                    // the builder and the final copy, each rounded up to whole regions
                    regionsReserved = true;
                    reserveAlways(2 * GrpcConversionBudget.heapRegionSize());
                }
            }
            updateNextCheck();
        }

        @Override
        public Appendable append(CharSequence csq) {
            CharSequence text = csq == null ? "null" : csq;
            makeRoom(text.length());
            builder.append(text);
            return this;
        }

        @Override
        public Appendable append(CharSequence csq, int start, int end) {
            CharSequence text = csq == null ? "null" : csq;
            makeRoom(end - start);
            builder.append(text, start, end);
            return this;
        }

        @Override
        public Appendable append(char c) {
            makeRoom(1);
            builder.append(c);
            return this;
        }

        @Override
        public String toString() {
            return builder.toString();
        }
    }
}
