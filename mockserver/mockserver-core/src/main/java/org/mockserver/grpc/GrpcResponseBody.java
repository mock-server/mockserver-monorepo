package org.mockserver.grpc;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Descriptors;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * The JSON form of a gRPC response body, shared by the forward path that records it and the
 * transports that frame it back to protobuf, so a recorded response replays as the stream it was.
 * <p>
 * One message is a JSON object. Any other number of messages is a JSON array with one element per
 * message, so a server stream that ended with no messages is {@code []}. That keeps it distinct from
 * an empty body, which means no message was authored and lets an {@code OK} response be filled in
 * with a synthesized example message.
 * <p>
 * {@code google.protobuf.Value} and {@code google.protobuf.ListValue} print as a JSON array
 * themselves, so for those output types an array body is always one message.
 */
public final class GrpcResponseBody {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private GrpcResponseBody() {
    }

    /**
     * Returns the JSON form of the decoded protobuf {@code messages}, within one conversion budget for the
     * whole body (see {@link GrpcJsonMessageConverter#toJson(List, Descriptors.Descriptor)}).
     */
    public static String toJson(List<byte[]> messages, Descriptors.Descriptor outputType, GrpcJsonMessageConverter converter) {
        return converter.toJson(messages, outputType);
    }

    /**
     * Returns the gRPC length-prefixed frames for a non-empty JSON body, one per message, so a body
     * of {@code []} returns no bytes at all.
     */
    public static byte[] toFrames(String json, Descriptors.Descriptor outputType, GrpcJsonMessageConverter converter) {
        if (!isMessageArray(json, outputType)) {
            return GrpcFrameCodec.encode(converter.toProtobuf(json, outputType));
        }
        return arrayToFrames(json, outputType, converter);
    }

    /**
     * Returns one gRPC length-prefixed frame for each element of the JSON array {@code json}, reading one
     * element at a time, so no more than one element's tree is held at once.
     */
    public static byte[] arrayToFrames(String json, Descriptors.Descriptor messageType, GrpcJsonMessageConverter converter) {
        try (JsonParser parser = OBJECT_MAPPER.createParser(json)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new GrpcException("Failed to convert JSON array to gRPC messages");
            }
            ByteArrayOutputStream frames = new ByteArrayOutputStream();
            JsonToken token;
            while ((token = parser.nextToken()) != JsonToken.END_ARRAY) {
                if (token == null) {
                    throw new GrpcException("Failed to convert JSON array to gRPC messages");
                }
                JsonNode element = OBJECT_MAPPER.readTree(parser);
                frames.write(GrpcFrameCodec.encode(converter.toProtobuf(element == null ? "null" : element.toString(), messageType)));
            }
            return frames.toByteArray();
        } catch (IOException e) {
            throw new GrpcException("Failed to convert JSON array to gRPC messages", e);
        } catch (StackOverflowError | OutOfMemoryError e) {
            throw converter.refusedArray(messageType, json.length(), e);
        }
    }

    /**
     * Whether a body of this output type can carry any number of messages; false for the types
     * whose single message is itself a JSON array.
     */
    public static boolean preservesMessageCount(Descriptors.Descriptor outputType) {
        String fullName = outputType.getFullName();
        return !"google.protobuf.Value".equals(fullName) && !"google.protobuf.ListValue".equals(fullName);
    }

    private static boolean isMessageArray(String json, Descriptors.Descriptor outputType) {
        if (!preservesMessageCount(outputType)) {
            return false;
        }
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (!Character.isWhitespace(c)) {
                return c == '[';
            }
        }
        return false;
    }
}
