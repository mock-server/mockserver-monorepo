package org.mockserver.matchers;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.openapi.examples.BoundedExampleWriter;

import java.io.IOException;

/**
 * Caps the schema text one request matcher build writes at the limit its parsed spec was checked against when it
 * was loaded (see {@code OpenAPIParser.LoadedSpec#schemaCharacterLimit}), so the build fails rather than writes on if
 * it would ever go past it. A budget is single-threaded and used for one matcher build.
 */
final class OpenAPIMatcherSchemaBudget {

    private final long maxCharacters;
    private long characters;

    OpenAPIMatcherSchemaBudget(long maxCharacters) {
        this.maxCharacters = maxCharacters;
    }

    /**
     * A budget of twice the spec's checked limit, as that check estimates sizes rather than writing them.
     */
    static OpenAPIMatcherSchemaBudget forLimit(long schemaCharacterLimit) {
        return new OpenAPIMatcherSchemaBudget(schemaCharacterLimit > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : schemaCharacterLimit * 2);
    }

    /**
     * @throws OpenAPIMatcherTooLargeException when the build would pass its limit
     */
    String write(ObjectWriter writer, Schema<?> schema) throws IOException {
        String json = BoundedExampleWriter.writeJson(writer, schema, maxCharacters - characters, this::tooLarge);
        characters += json.length();
        return json;
    }

    long getCharacters() {
        return characters;
    }

    long getMaxCharacters() {
        return maxCharacters;
    }

    private OpenAPIMatcherTooLargeException tooLarge() {
        return new OpenAPIMatcherTooLargeException("the request matcher for this specification would write more than " + maxCharacters + " characters of schema text, raise maxOpenAPISchemaGrowth or minOpenAPIGrowthCharacters to load it");
    }

    static final class OpenAPIMatcherTooLargeException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        OpenAPIMatcherTooLargeException(String message) {
            super(message);
        }
    }
}
