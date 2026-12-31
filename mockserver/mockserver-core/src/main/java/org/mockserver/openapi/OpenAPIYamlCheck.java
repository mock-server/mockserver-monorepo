package org.mockserver.openapi;

import io.swagger.v3.parser.util.DeserializationUtils;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.CollectionEndEvent;
import org.yaml.snakeyaml.events.CollectionStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.ScalarEvent;

import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks a YAML spec document before swagger-parser reads it. Each alias copies what it names when the document is
 * read, so the size it would reach is worked out from the parser events alone, without building it.
 */
final class OpenAPIYamlCheck {

    // what swagger-parser reports when it stops at its own YAML limits and reads the document without its aliases
    private static final String ALIASES_PAST_LIMIT = "Number of aliases for non-scalar nodes exceeds the specified max";
    private static final String REFERENCES_PAST_LIMIT = "snake-yaml result exceeds max references";
    // swagger-parser builds what an alias copies several times over (SnakeYAML's objects, the JSON it writes them as,
    // the tree it reads back, the model), so a copy is weighted by about the bytes of heap that takes
    static final long COPIED_COLLECTION_CHARACTERS = 512L;
    static final long COPIED_SCALAR_CHARACTERS = 64L;
    static final long COPIED_CHARACTER_WEIGHT = 4L;
    // a character the spec writes itself takes tens of bytes once built, so the alias minimum is scaled to match
    static final long MINIMUM_FACTOR = 16L;

    private OpenAPIYamlCheck() {
    }

    /**
     * What a document builds once its aliases are copied.
     *
     * @param characters  its characters, each part an alias copies weighted as {@link #copied}
     * @param collections its mappings and sequences
     * @param aliasGrowth the characters its aliases add, counted in the same way, so 0 for a document without any;
     *                    swagger-parser builds a referenced document again for each part of it a reference names
     */
    record Expansion(long characters, long collections, long aliasGrowth) {

        /**
         * @return what reading the same content again adds: what its aliases add, its own characters counted already
         */
        Expansion reread() {
            return new Expansion(aliasGrowth, collections, aliasGrowth);
        }
    }

    /**
     * @return what the document builds: for JSON, which has no aliases, its length
     * @throws OpenAPISpecTooLargeException when the document's aliases would grow it past its limit, or to more
     *                                      mappings and sequences than swagger-parser reads with its aliases
     */
    static Expansion check(String content, OpenAPIExpansionLimits limits) {
        if (content == null) {
            return new Expansion(0, 0, 0);
        }
        if (isJson(content)) {
            return new Expansion(content.length(), 0, 0);
        }
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setCodePointLimit(Integer.MAX_VALUE);
        loaderOptions.setMaxAliasesForCollections(Integer.MAX_VALUE);
        // each piece is {characters, mappings and sequences, what a copy of it weighs}, once its aliases are copied
        Map<String, long[]> anchored = new HashMap<>();
        Deque<long[]> open = new ArrayDeque<>();
        Deque<String> openAnchors = new ArrayDeque<>();
        long limit = limits.aliasLimit(content.length());
        long collectionLimit = DeserializationUtils.getOptions().getMaxYamlReferences();
        long[] root = {0, 0, 0};
        long unaliased = 0;
        try {
            for (Event event : new Yaml(loaderOptions).parse(new StringReader(content))) {
                long[] piece = null;
                if (event instanceof CollectionStartEvent start) {
                    open.push(new long[]{2, 1, COPIED_COLLECTION_CHARACTERS});
                    unaliased += 2;
                    openAnchors.push(start.getAnchor() != null ? start.getAnchor() : "");
                } else if (event instanceof CollectionEndEvent && !open.isEmpty()) {
                    piece = open.pop();
                    String anchor = openAnchors.pop();
                    if (!anchor.isEmpty()) {
                        anchored.put(anchor, piece);
                    }
                } else if (event instanceof ScalarEvent scalar) {
                    long characters = scalar.getValue().length() + 3L;
                    piece = new long[]{characters, 0, copied(copiedLength(scalar.getValue()) + 3L)};
                    unaliased = OpenAPISchemaExpansion.add(unaliased, characters);
                    if (scalar.getAnchor() != null) {
                        anchored.put(scalar.getAnchor(), piece);
                    }
                } else if (event instanceof AliasEvent alias) {
                    long[] named = anchored.getOrDefault(alias.getAnchor(), new long[]{3, 0, 3});
                    piece = new long[]{named[2], named[1], named[2]};
                    unaliased += 3;
                }
                if (piece != null) {
                    long[] parent = open.isEmpty() ? root : open.peek();
                    parent[0] = OpenAPISchemaExpansion.add(parent[0], piece[0]);
                    parent[1] = OpenAPISchemaExpansion.add(parent[1], piece[1]);
                    parent[2] = OpenAPISchemaExpansion.add(parent[2], piece[2]);
                    if (piece[0] > limit || root[0] > limit) {
                        throw new OpenAPISpecTooLargeException("its YAML aliases would grow it past an estimated " + limit + " bytes of memory to build, " + limits.describeAliases(content.length()));
                    }
                    if (piece[1] > collectionLimit || root[1] > collectionLimit) {
                        throw new OpenAPISpecTooLargeException("its YAML aliases would expand it to more than " + collectionLimit + " mappings and sequences, the most swagger-parser reads with its aliases; raise the maxYamlReferences system property to load it");
                    }
                }
            }
        } catch (YAMLException syntaxError) {
            // left for swagger-parser to report as before; everything read up to the error has been checked
        }
        return new Expansion(root[0], root[1], Math.max(0, root[0] - unaliased));
    }

    /**
     * @throws OpenAPISpecTooLargeException when swagger-parser stopped at its own YAML limits and read the document
     *                                      without what its aliases name
     */
    static void checkMessages(List<String> messages) {
        if (messages == null) {
            return;
        }
        for (String message : messages) {
            if (isPastAliasLimit(message)) {
                throw new OpenAPISpecTooLargeException("its YAML uses more aliases than swagger-parser reads (" + message + "); raise the maxYamlAliasesForCollections or maxYamlReferences system property to load it");
            }
        }
    }

    static boolean isPastAliasLimit(String message) {
        return message != null && (message.contains(ALIASES_PAST_LIMIT) || message.contains(REFERENCES_PAST_LIMIT));
    }

    /**
     * @return what a copy of a scalar of {@code characters} weighs; a copied mapping or sequence weighs
     * {@link #COPIED_COLLECTION_CHARACTERS} as well as what it holds
     */
    private static long copied(long characters) {
        return OpenAPISchemaExpansion.add(COPIED_SCALAR_CHARACTERS, OpenAPISchemaExpansion.multiply(COPIED_CHARACTER_WEIGHT, characters));
    }

    /**
     * @return the characters a copy of {@code value} is counted as: those Jackson writes it as inside a JSON string,
     * as swagger-parser writes each copy out as JSON (two for a quote, a backslash or a control character with a
     * short escape, six for any other control character), and one more for each character above U+00FF, which takes
     * two bytes rather than one; it also makes the rest of its string take two bytes a character, which the limits'
     * measured ceiling allows for rather than this count
     */
    static long copiedLength(String value) {
        long length = value.length();
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '"' || character == '\\' || character > 0xFF) {
                length += 1;
            } else if (character < ' ') {
                length += character == '\b' || character == '\t' || character == '\n' || character == '\f' || character == '\r' ? 1 : 5;
            }
        }
        return length;
    }

    /**
     * As swagger-parser decides between its JSON and YAML readers: {@code content.trim().startsWith("{")}.
     */
    private static boolean isJson(String content) {
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) > ' ') {
                return content.charAt(i) == '{';
            }
        }
        return false;
    }
}
