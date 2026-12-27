package org.mockserver.openapi.examples;

import com.fasterxml.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.io.Writer;
import java.util.function.Supplier;

/**
 * A {@link Writer} that collects a serialised example and throws
 * {@link GeneratedExampleTooLargeException} as soon as it would exceed a character limit, so
 * serialising an example cannot grow the heap past that limit; serialisation can amplify an example,
 * for example pretty-print indentation grows with nesting depth and XML repeats each element name.
 */
public final class BoundedExampleWriter extends Writer {

    private final StringBuilder buffer = new StringBuilder();
    private final long maxCharacters;
    private final Supplier<? extends RuntimeException> tooLarge;
    private RuntimeException thrown;

    public BoundedExampleWriter(long maxCharacters) {
        this(maxCharacters, () -> new GeneratedExampleTooLargeException("generated example would be too large, its serialised form exceeds the limit of " + maxCharacters + " characters"));
    }

    private BoundedExampleWriter(long maxCharacters, Supplier<? extends RuntimeException> tooLarge) {
        this.maxCharacters = maxCharacters;
        this.tooLarge = tooLarge;
    }

    /**
     * Serialises {@code value} as JSON with {@code writer}, failing once the output passes
     * {@code maxCharacters}.
     */
    public static String writeJson(ObjectWriter writer, Object value, long maxCharacters) throws IOException {
        return write(writer, value, new BoundedExampleWriter(maxCharacters));
    }

    /**
     * Serialises {@code value} as JSON with {@code writer}, throwing what {@code tooLarge} supplies once the output
     * passes {@code maxCharacters}.
     */
    public static String writeJson(ObjectWriter writer, Object value, long maxCharacters, Supplier<? extends RuntimeException> tooLarge) throws IOException {
        return write(writer, value, new BoundedExampleWriter(maxCharacters, tooLarge));
    }

    /**
     * Serialises a GENERATED example within {@link GenerationOptions#maxSerialisedCharacters()} and charges
     * the result to the import total of {@code options}, if any ({@code null} options mean the defaults).
     */
    public static String writeJson(ObjectWriter writer, Object value, GenerationOptions options) throws IOException {
        if (options == null) {
            return writeJson(writer, value, GenerationBudget.maxSerialisedCharacters(GenerationBudget.DEFAULT_MAX_CHARACTERS));
        }
        long limit = options.maxSerialisedCharacters();
        String json = write(writer, value, new BoundedExampleWriter(limit, () -> options.serialisedTooLarge(limit)));
        return GenerationOptions.keep(options, json);
    }

    /**
     * Serialises an AUTHOR example (one written in the spec) within the same serialised limit as a
     * generated one, {@link GenerationOptions#maxSerialisedCharacters()}, because pretty-printing a deeply
     * nested example can make it far larger than the spec; an import copies it into every operation that
     * references it, so each copy is also charged to the import total. Without an import total it is unbounded.
     */
    public static String writeAuthorJson(ObjectWriter writer, Object value, GenerationOptions options) throws IOException {
        if (options == null || options.getImportTotal() == null) {
            return writer.writeValueAsString(value);
        }
        long limit = options.maxSerialisedCharacters();
        String json = write(writer, value, new BoundedExampleWriter(limit, () -> options.authorSerialisedTooLarge(limit)));
        return GenerationOptions.keep(options, json);
    }

    private static String write(ObjectWriter writer, Object value, BoundedExampleWriter bounded) throws IOException {
        try {
            writer.writeValue(bounded, value);
        } catch (IOException | RuntimeException failure) {
            if (bounded.thrown != null) {
                throw bounded.thrown;
            }
            // Jackson wraps an exception thrown by a serializer's output in a JsonMappingException
            GeneratedExampleTooLargeException tooLarge = tooLargeCause(failure);
            if (tooLarge != null) {
                throw tooLarge;
            }
            throw failure;
        }
        return bounded.toString();
    }

    static GeneratedExampleTooLargeException tooLargeCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof GeneratedExampleTooLargeException tooLarge) {
                return tooLarge;
            }
        }
        return null;
    }

    @Override
    public void write(char[] characters, int offset, int length) {
        ensureCapacity(length);
        buffer.append(characters, offset, length);
    }

    @Override
    public void write(String string, int offset, int length) {
        ensureCapacity(length);
        buffer.append(string, offset, offset + length);
    }

    @Override
    public void write(int character) {
        ensureCapacity(1);
        buffer.append((char) character);
    }

    private void ensureCapacity(int length) {
        if (length > maxCharacters - buffer.length()) {
            thrown = tooLarge.get();
            throw thrown;
        }
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }

    @Override
    public String toString() {
        return buffer.toString();
    }
}
