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
    // a mapping or sequence an alias copies is built as an object, which takes far more memory than its "{}" or "[]"
    static final long COPIED_COLLECTION_CHARACTERS = 32L;

    private OpenAPIYamlCheck() {
    }

    /**
     * What a document builds once its aliases are copied.
     *
     * @param characters  its characters, each mapping and sequence an alias copies counted as
     *                    {@link #COPIED_COLLECTION_CHARACTERS}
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
        // each piece is {characters, mappings and sequences, those of them aliases copy}, once its aliases are copied
        Map<String, long[]> anchored = new HashMap<>();
        Deque<long[]> open = new ArrayDeque<>();
        Deque<String> openAnchors = new ArrayDeque<>();
        long limit = limits.limit(content.length(), limits.referenceGrowth());
        long collectionLimit = DeserializationUtils.getOptions().getMaxYamlReferences();
        long[] root = {0, 0, 0};
        long unaliased = 0;
        try {
            for (Event event : new Yaml(loaderOptions).parse(new StringReader(content))) {
                long[] piece = null;
                if (event instanceof CollectionStartEvent start) {
                    open.push(new long[]{2, 1, 0});
                    unaliased += 2;
                    openAnchors.push(start.getAnchor() != null ? start.getAnchor() : "");
                } else if (event instanceof CollectionEndEvent && !open.isEmpty()) {
                    piece = open.pop();
                    String anchor = openAnchors.pop();
                    if (!anchor.isEmpty()) {
                        anchored.put(anchor, piece);
                    }
                } else if (event instanceof ScalarEvent scalar) {
                    piece = new long[]{scalar.getValue().length() + 3L, 0, 0};
                    unaliased = OpenAPISchemaExpansion.add(unaliased, piece[0]);
                    if (scalar.getAnchor() != null) {
                        anchored.put(scalar.getAnchor(), piece);
                    }
                } else if (event instanceof AliasEvent alias) {
                    long[] named = anchored.getOrDefault(alias.getAnchor(), new long[]{3, 0, 0});
                    piece = new long[]{named[0], named[1], named[1]};
                    unaliased += 3;
                }
                if (piece != null) {
                    long[] parent = open.isEmpty() ? root : open.peek();
                    parent[0] = OpenAPISchemaExpansion.add(parent[0], piece[0]);
                    parent[1] = OpenAPISchemaExpansion.add(parent[1], piece[1]);
                    parent[2] = OpenAPISchemaExpansion.add(parent[2], piece[2]);
                    if (weighted(piece) > limit || weighted(root) > limit) {
                        throw new OpenAPISpecTooLargeException("its YAML aliases would expand it to more than " + limit + " characters, " + limits.describe("maxOpenAPIReferenceGrowth", limits.referenceGrowth(), content.length()));
                    }
                    if (piece[1] > collectionLimit || root[1] > collectionLimit) {
                        throw new OpenAPISpecTooLargeException("its YAML aliases would expand it to more than " + collectionLimit + " mappings and sequences, the most swagger-parser reads with its aliases; raise the maxYamlReferences system property to load it");
                    }
                }
            }
        } catch (YAMLException syntaxError) {
            // left for swagger-parser to report as before; everything read up to the error has been checked
        }
        return new Expansion(weighted(root), root[1], Math.max(0, weighted(root) - unaliased));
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
     * @return the characters of a piece, each mapping and sequence an alias copies counted as
     * {@link #COPIED_COLLECTION_CHARACTERS}
     */
    private static long weighted(long[] piece) {
        return OpenAPISchemaExpansion.add(piece[0], OpenAPISchemaExpansion.multiply(COPIED_COLLECTION_CHARACTERS, piece[2]));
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
