package org.mockserver.serialization.serializers.body;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.mockserver.model.JsonBody;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.JsonBodyDTO;

import java.io.IOException;
import java.util.Arrays;

/**
 * @author jamesdbloom
 */
public class JsonBodyDTOSerializer extends StdSerializer<JsonBodyDTO> {

    private static final long serialVersionUID = 1L;

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper()
        .copy()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    private final boolean serialiseDefaultValues;

    public JsonBodyDTOSerializer(boolean serialiseDefaultValues) {
        super(JsonBodyDTO.class);
        this.serialiseDefaultValues = serialiseDefaultValues;
    }

    @Override
    public void serialize(JsonBodyDTO jsonBodyDTO, JsonGenerator jgen, SerializerProvider provider) throws IOException {
        boolean notNonDefault = jsonBodyDTO.getNot() != null && jsonBodyDTO.getNot();
        boolean optionalNonDefault = jsonBodyDTO.getOptional() != null && jsonBodyDTO.getOptional();
        boolean contentTypeNonDefault = jsonBodyDTO.getContentType() != null && !jsonBodyDTO.getContentType().equals(JsonBody.DEFAULT_JSON_CONTENT_TYPE.toString());
        boolean matchTypeNonDefault = jsonBodyDTO.getMatchType() != JsonBody.DEFAULT_MATCH_TYPE;
        boolean matchNumbersAsStringsNonDefault = jsonBodyDTO.isMatchNumbersAsStrings();
        JsonNode jsonNode = JsonBodySerializer.readTreeOrNull(jsonBodyDTO.getJson());
        boolean notJson = jsonNode == null;
        // the original wire bytes cannot be reconstructed from the serialised JSON value when they differ
        // from the canonical serialisation of the parsed tree (e.g. recorded requests with original spacing) -
        // in that case emit them explicitly so getBodyAsRawBytes()/getBodyAsOriginalRawBytes() round-trip exactly.
        // this is scoped to the recorded-request retrieval path only (via the per-call "emitRawBytes" attribute) so
        // matcher/expectation serialisation and diagnostic mismatch logs stay clean (see #2374); the expensive
        // canonical re-serialisation + comparison is only computed when the attribute is set and rawBytes is present
        boolean rawBytesNonDefault = Boolean.TRUE.equals(provider.getAttribute("emitRawBytes"))
            && !notJson
            && jsonBodyDTO.getRawBytes() != null
            && !Arrays.equals(jsonBodyDTO.getRawBytes(), OBJECT_MAPPER.writeValueAsBytes(jsonNode));
        if (serialiseDefaultValues || notNonDefault || optionalNonDefault || contentTypeNonDefault || matchTypeNonDefault || matchNumbersAsStringsNonDefault || rawBytesNonDefault || notJson) {
            jgen.writeStartObject();
            if (notNonDefault) {
                jgen.writeBooleanField("not", jsonBodyDTO.getNot());
            }
            if (optionalNonDefault) {
                jgen.writeBooleanField("optional", jsonBodyDTO.getOptional());
            }
            if (contentTypeNonDefault) {
                jgen.writeStringField("contentType", jsonBodyDTO.getContentType());
            }
            jgen.writeStringField("type", jsonBodyDTO.getType().name());
            if (notJson) {
                // a JSON body may hold text that is not JSON; a string "json" field is read back as that text
                jgen.writeStringField("json", jsonBodyDTO.getJson());
            } else if (jsonNode.isValueNode()) {
                jgen.writeFieldName("json");
                JsonBodySerializer.writeScalar(jsonBodyDTO.getJson(), jsonNode, jgen);
            } else {
                jgen.writeObjectField("json", jsonNode);
            }
            if (rawBytesNonDefault) {
                jgen.writeObjectField("rawBytes", jsonBodyDTO.getRawBytes());
            }
            if (matchTypeNonDefault) {
                jgen.writeStringField("matchType", jsonBodyDTO.getMatchType().name());
            }
            if (matchNumbersAsStringsNonDefault) {
                jgen.writeBooleanField("matchNumbersAsStrings", true);
            }
            jgen.writeEndObject();
        } else {
            if (jsonNode.isValueNode()) {
                JsonBodySerializer.writeScalar(jsonBodyDTO.getJson(), jsonNode, jgen);
            } else {
                jgen.writeObject(jsonNode);
            }
        }
    }
}
