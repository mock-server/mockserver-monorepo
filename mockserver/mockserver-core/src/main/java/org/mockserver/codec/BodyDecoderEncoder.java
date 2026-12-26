package org.mockserver.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.mockserver.model.*;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.model.JsonBody.DEFAULT_MATCH_TYPE;

@SuppressWarnings("rawtypes")
public class BodyDecoderEncoder {

    public ByteBuf bodyToByteBuf(Body body, String contentTypeHeader) {
        SegmentedBytes segmentedBytes = wireSegments(body);
        if (segmentedBytes != null) {
            return segmentsToByteBuf(segmentedBytes);
        }
        byte[] bytes = bodyToBytes(body, contentTypeHeader);
        if (bytes != null) {
            return Unpooled.wrappedBuffer(bytes);
        } else {
            return Unpooled.EMPTY_BUFFER;
        }
    }

    /**
     * The most chunks one response body is cut into. Each chunk costs a slice, an HTTP content message and, once
     * encoded, its chunk-size line and outbound-buffer entries, a few hundred bytes of heap whatever its size, so
     * a body that would need more is cut into chunks of {@code ceil(length / MAX_CHUNKS)} bytes instead.
     */
    public static final int MAX_CHUNKS = 16_384;

    public ByteBuf[] bodyToByteBuf(Body body, String contentTypeHeader, int chunkSize) {
        return chunks(bodyToByteBuf(body, contentTypeHeader), chunkSize);
    }

    /**
     * Cuts {@code body} into chunks of {@link #effectiveChunkSize} bytes, the last one shorter, as retained slices
     * of it, so no body byte is copied. Takes ownership of {@code body}: each chunk holds a reference to it, and it
     * is freed once every chunk is released.
     */
    public static ByteBuf[] chunks(ByteBuf body, int chunkSize) {
        int length = body.readableBytes();
        if (chunkSize <= 0 || length <= chunkSize) {
            return new ByteBuf[]{body};
        }
        int size = effectiveChunkSize(length, chunkSize);
        int count = (int) (((long) length + size - 1) / size);
        ByteBuf[] chunks = new ByteBuf[count];
        try {
            int start = body.readerIndex();
            for (int i = 0; i < count; i++) {
                int offset = i * size;
                chunks[i] = body.retainedSlice(start + offset, Math.min(size, length - offset));
            }
        } catch (Throwable throwable) {
            for (ByteBuf chunk : chunks) {
                if (chunk != null) {
                    chunk.release();
                }
            }
            throw throwable;
        } finally {
            body.release();
        }
        return chunks;
    }

    /**
     * The chunk size a body of {@code bodyLength} bytes is cut with: {@code chunkSize}, raised only as far as needed
     * to cut it into at most {@link #MAX_CHUNKS} chunks.
     */
    public static int effectiveChunkSize(int bodyLength, int chunkSize) {
        int floor = (int) (((long) bodyLength + MAX_CHUNKS - 1) / MAX_CHUNKS);
        return Math.max(chunkSize, floor);
    }

    /**
     * The segments of a body built from segmented bytes, wrapped in order without a copy.
     */
    public static ByteBuf segmentsToByteBuf(SegmentedBytes segmentedBytes) {
        if (segmentedBytes.size() == 0) {
            return Unpooled.EMPTY_BUFFER;
        }
        return Unpooled.wrappedBuffer(segmentedBytes.asByteBuffers());
    }

    /**
     * The segments a body built from segmented bytes holds, or null for any other body. They are its bytes
     * on the wire whatever the header says: a text body's are encoded in its declared charset, which wins
     * over the header's, as {@link #bodyToBytes} reuses a materialised body's bytes.
     */
    public static SegmentedBytes wireSegments(Body body) {
        if (body instanceof StringBody) {
            return ((StringBody) body).getSegmentedBytes();
        }
        return body instanceof BinaryBody ? ((BinaryBody) body).getSegmentedBytes() : null;
    }

    byte[] bodyToBytes(Body body, String contentTypeHeader) {
        if (body != null) {
            if (body instanceof BinaryBody) {
                return body.getRawBytes();
            }
            SegmentedBytes segmentedBytes = wireSegments(body);
            if (segmentedBytes != null) {
                return segmentedBytes.toByteArray();
            }
            // Not getValue(): a response is logged before it is written, so its log entry may already be
            // retained and released; a caching read would re-attach the decoded String to it, uncounted.
            Object value = body.getValueWithoutCaching();
            if (value instanceof String) {
                Charset contentTypeCharset = MediaType.parse(contentTypeHeader).getCharsetOrDefault();
                Charset bodyCharset = body.getCharset(contentTypeCharset);
                Charset wireCharset = bodyCharset != null ? bodyCharset : MediaType.DEFAULT_TEXT_HTTP_CHARACTER_SET;
                // When the body carries its OWN declared charset (e.g. withBody(json, JSON_UTF_8) or
                // withBody(string, charset)), StringBody/JsonBody/XmlBody already materialised rawBytes
                // in exactly that charset, and the wire charset always resolves to that same declared
                // charset (a declared charset wins over the header - see getCharset). So the model bytes
                // are byte-identical to value.getBytes(wireCharset): reuse them and skip a second
                // whole-body encode and its allocation. This is a pure charset-object comparison, no
                // per-byte scan, so it costs the hot path nothing. It deliberately does NOT fire when the
                // body has no declared charset (declaredCharset == null) - the withBody(String) shape,
                // whose rawBytes use the ISO-8859-1 default and can differ from a UTF-8 wire - forcing the
                // correct re-encode there and never emitting a lossy body.
                Charset declaredCharset = body.getCharset(null);
                byte[] materialised = body.getRawBytes();
                if (materialised != null && declaredCharset != null && declaredCharset.equals(wireCharset)) {
                    return materialised;
                }
                return BodyTextEncoder.encode((String) value, wireCharset);
            } else {
                return body.getRawBytes();
            }
        }
        return null;
    }

    public BodyWithContentType byteBufToBody(ByteBuf content, String contentTypeHeader) {
        if (content != null && content.readableBytes() > 0) {
            byte[] bodyBytes = new byte[content.readableBytes()];
            content.readBytes(bodyBytes);
            return bytesToBody(bodyBytes, contentTypeHeader);
        }
        return null;
    }

    public BodyWithContentType bytesToBody(byte[] bodyBytes, String contentTypeHeader) {
        if (bodyBytes.length > 0) {
            MediaType mediaType = MediaType.parse(contentTypeHeader);
            if (mediaType.isJson()) {
                return new JsonBody(
                    new String(bodyBytes, mediaType.getCharsetOrDefault()),
                    bodyBytes,
                    mediaType,
                    DEFAULT_MATCH_TYPE
                );
            } else if (mediaType.isXml()) {
                return new XmlBody(
                    new String(bodyBytes, mediaType.getCharsetOrDefault()),
                    bodyBytes,
                    mediaType
                );
            } else if (isBlank(contentTypeHeader)) {
                // No Content-Type: keep a String view only when the bytes are valid UTF-8, so it
                // re-encodes to exactly the bytes received. Anything else stays binary; decoding it
                // would turn each malformed byte into U+FFFD (3 bytes), corrupting forwarded bodies.
                String text = decodeIfValidUtf8(bodyBytes);
                if (text != null) {
                    return new StringBody(text, bodyBytes, false, null);
                }
                return new BinaryBody(bodyBytes, null);
            } else if (mediaType.isString()) {
                return new StringBody(
                    new String(bodyBytes, mediaType.getCharsetOrDefault()),
                    bodyBytes,
                    false,
                    mediaType
                );
            } else {
                return new BinaryBody(bodyBytes, mediaType);
            }
        }
        return null;
    }

    /**
     * The bytes decoded as UTF-8, or {@code null} when they are not valid UTF-8 and so could not be
     * re-encoded to the same bytes.
     */
    public static String decodeIfValidUtf8(byte[] bytes) {
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        // the lenient decode replaces every malformed sequence with U+FFFD, so its absence proves the
        // bytes are valid; a U+FFFD that was genuinely encoded in the input needs the strict check
        if (decoded.indexOf('\uFFFD') < 0) {
            return decoded;
        }
        return isValidUtf8(bytes) ? decoded : null;
    }

    private static boolean isValidUtf8(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        // validate through a small reused buffer rather than a second copy the size of the body
        CharBuffer out = CharBuffer.allocate(8192);
        CoderResult result;
        do {
            out.clear();
            result = decoder.decode(in, out, true);
            if (result.isError()) {
                return false;
            }
        } while (result.isOverflow());
        out.clear();
        return !decoder.flush(out).isError();
    }
}
