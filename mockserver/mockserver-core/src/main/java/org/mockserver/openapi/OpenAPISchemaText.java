package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.openapi.examples.BoundedExampleWriter;

import java.io.IOException;

/**
 * Writes a schema of a loaded spec as JSON for validation within the spec's
 * {@link OpenAPIParser.LoadedSpec#schemaCharacterLimit()}, so a schema whose text would be larger fails that
 * validation rather than being written out in full. A schema measured over the limit when the spec was loaded is
 * refused without being written, as writing converts the whole schema before any of it is output.
 */
final class OpenAPISchemaText {

    private OpenAPISchemaText() {
    }

    static String write(ObjectMapper mapper, Schema<?> schema, OpenAPIParser.LoadedSpec loadedSpec) throws IOException {
        long maxCharacters = loadedSpec.schemaCharacterLimit();
        if (loadedSpec.schemasTooLargeToWrite().contains(schema)) {
            throw tooLarge(maxCharacters);
        }
        return BoundedExampleWriter.writeJson(mapper.writer(), schema, maxCharacters, () -> tooLarge(maxCharacters));
    }

    private static IllegalArgumentException tooLarge(long maxCharacters) {
        return new IllegalArgumentException("the schema would take more than " + maxCharacters + " characters to write out, raise maxOpenAPISchemaGrowth or minOpenAPIGrowthCharacters to validate against it");
    }
}
