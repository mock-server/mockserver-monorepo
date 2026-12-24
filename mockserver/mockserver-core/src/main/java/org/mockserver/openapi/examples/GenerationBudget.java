package org.mockserver.openapi.examples;

import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Hard output budget for a single {@link ExampleBuilder} generation run. It counts every generated
 * value (a "node") and every character of a generated string value or property name, and throws
 * {@link GeneratedExampleTooLargeException} as soon as either count exceeds its limit, so the heap a
 * run uses stays proportional to the budget whatever the schema asks for.
 *
 * <p>A run budget may belong to an import-level total (see {@link GenerationOptions#forImport}),
 * which every run of one OpenAPI import also charges, so many operations cannot add up to an
 * unbounded total. The import total also counts every serialised example the import KEEPS (bodies,
 * headers, parameter values, author examples), because serialisation can be far larger than what
 * was generated: pretty-print indentation grows with depth, and author examples are copied into
 * every operation that references them.</p>
 *
 * <p>A budget is mutable and single-threaded: {@link GenerationOptions#forRun(GenerationOptions)}
 * creates a fresh one for every run.</p>
 */
public final class GenerationBudget {

    /**
     * Default limit on the number of values in one generated example.
     */
    public static final long DEFAULT_MAX_NODES = 100_000L;

    /**
     * Default limit on the characters of string values and property names in one generated example.
     */
    public static final long DEFAULT_MAX_CHARACTERS = 1_000_000L;

    /**
     * Default limit on the values generated for all the examples of one OpenAPI import
     * ({@code maxOpenAPIImportExampleValues}).
     */
    public static final long DEFAULT_MAX_IMPORT_NODES = 20 * DEFAULT_MAX_NODES;

    /**
     * Default limit on the characters generated for all the examples of one OpenAPI import
     * ({@code maxOpenAPIImportExampleCharacters}).
     */
    public static final long DEFAULT_MAX_IMPORT_CHARACTERS = 20 * DEFAULT_MAX_CHARACTERS;

    /**
     * Default limit on the serialised characters of every example one OpenAPI import keeps
     * ({@code maxOpenAPIImportSerializedExampleCharacters}).
     */
    public static final long DEFAULT_MAX_IMPORT_SERIALISED_CHARACTERS = 20 * DEFAULT_MAX_CHARACTERS;

    /**
     * How many serialised characters (JSON or XML) one generated character may become; structure,
     * XML end tags and namespace declarations are not charged while generating.
     */
    public static final int SERIALISED_CHARACTERS_PER_CHARACTER = 4;

    private final long maxNodes;
    private final long maxCharacters;
    // only for an import total: the serialised characters every kept example of the import may use
    private final long maxSerialisedCharacters;
    private final GenerationBudget importTotal;
    // true for the import-level total itself, which only changes the exception message
    private final boolean importScope;
    // true for a budget that bounds how far an author example expands, which only changes the exception message
    private final boolean authorExampleScope;
    private long nodes;
    private long characters;
    private long serialisedCharacters;
    // cost of each $ref model generated in this run, charged again whenever the cached example is reused
    private Map<String, long[]> referenceCosts;
    // schemas (or their author examples) this run has already used once
    private Set<Object> usedSchemas;
    // the pooled generator this run's pattern and time values come from, see GenerationOptions#placeholderPatternGenerator;
    // held here, not on the options, because the options are copied more often and this field fits the budget's padding
    SampleDataGenerator placeholderGenerator;
    // the character reads this run's pattern checks have left, see BoundedPattern
    private BoundedPattern.Reads patternReads;

    GenerationBudget(long maxNodes, long maxCharacters, GenerationBudget importTotal) {
        this(maxNodes, maxCharacters, Long.MAX_VALUE, importTotal, false, false);
    }

    private GenerationBudget(long maxNodes, long maxCharacters, long maxSerialisedCharacters, GenerationBudget importTotal, boolean importScope, boolean authorExampleScope) {
        this.maxNodes = maxNodes;
        this.maxCharacters = maxCharacters;
        this.maxSerialisedCharacters = maxSerialisedCharacters;
        this.importTotal = importTotal;
        this.importScope = importScope;
        this.authorExampleScope = authorExampleScope;
    }

    static GenerationBudget importTotal(long maxNodes, long maxCharacters, long maxSerialisedCharacters) {
        return new GenerationBudget(maxNodes, maxCharacters, maxSerialisedCharacters, null, true, false);
    }

    static GenerationBudget authorExample(long maxNodes, long maxCharacters, GenerationBudget importTotal) {
        return new GenerationBudget(maxNodes, maxCharacters, Long.MAX_VALUE, importTotal, false, true);
    }

    /**
     * Records that {@code schema}, or its author example, is used. Only a repeat use is charged: the first
     * copy is already in the parsed spec, but the parser inlines a {@code $ref} schema wherever it is
     * used, so one schema and its example can be reached many times.
     *
     * @return true when this run has used {@code schema} before
     */
    public boolean isRepeatUse(Object schema) {
        if (usedSchemas == null) {
            usedSchemas = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        return !usedSchemas.add(schema);
    }

    /**
     * @param configuration the server's configuration, whose {@code maxOpenAPIImport*} limits the total takes, or
     *                      {@code null} for the static configuration properties
     * @return a new import total, to share between several specs imported by one request (pass it to
     * {@link GenerationOptions#forImport(GenerationOptions, GenerationBudget, Configuration)})
     */
    public static GenerationBudget newImportTotal(Configuration configuration) {
        if (configuration != null) {
            return importTotal(configuration.maxOpenAPIImportExampleValues(), configuration.maxOpenAPIImportExampleCharacters(), configuration.maxOpenAPIImportSerializedExampleCharacters());
        }
        return importTotal(ConfigurationProperties.maxOpenAPIImportExampleValues(), ConfigurationProperties.maxOpenAPIImportExampleCharacters(), ConfigurationProperties.maxOpenAPIImportSerializedExampleCharacters());
    }

    /**
     * The character reads left for this run's pattern checks, which {@link BoundedPattern#find} reduces; a
     * run that is part of an import also spends the import total's, so one import cannot check for longer
     * than {@link BoundedPattern#READS_PER_IMPORT} allows, however many operations it has
     */
    BoundedPattern.Reads patternReads() {
        if (patternReads == null) {
            patternReads = importScope
                ? new BoundedPattern.Reads(BoundedPattern.READS_PER_IMPORT, null)
                : new BoundedPattern.Reads(BoundedPattern.READS_PER_RUN, importTotal != null ? importTotal.patternReads() : null);
        }
        return patternReads;
    }

    public long getMaxNodes() {
        return maxNodes;
    }

    public long getMaxCharacters() {
        return maxCharacters;
    }

    /**
     * @return the most characters the serialised form of one example generated with this budget may have
     */
    public long getMaxSerialisedCharacters() {
        return maxSerialisedCharacters(maxCharacters);
    }

    public static long maxSerialisedCharacters(long maxCharacters) {
        return maxCharacters > Long.MAX_VALUE / SERIALISED_CHARACTERS_PER_CHARACTER ? Long.MAX_VALUE : maxCharacters * SERIALISED_CHARACTERS_PER_CHARACTER;
    }

    public long getNodes() {
        return nodes;
    }

    public long getCharacters() {
        return characters;
    }

    /**
     * @return how many more characters this run may emit before it exceeds its own limit; the import
     * total is deliberately not considered, so a generated value never depends on earlier operations
     */
    public long remainingCharacters() {
        return maxCharacters - characters;
    }

    /**
     * Fails, as {@link #countNode()} would once they were generated, when {@code count} more values would pass
     * this run's own limit; counts nothing, and like {@link #remainingCharacters()} ignores the import total.
     */
    public void checkNodesFit(long count) {
        if (count > maxNodes - nodes) {
            throw tooManyNodes();
        }
    }

    /**
     * @return how many more serialised characters the examples of this import may keep
     */
    public long remainingSerialisedCharacters() {
        return maxSerialisedCharacters - serialisedCharacters;
    }

    void keepSerialised(long count) {
        if (count > maxSerialisedCharacters - serialisedCharacters) {
            serialisedCharacters = maxSerialisedCharacters;
            throw tooManySerialisedCharacters();
        }
        serialisedCharacters += count;
    }

    GeneratedExampleTooLargeException tooManySerialisedCharacters() {
        return new GeneratedExampleTooLargeException("generated examples would be too large, together they exceed the limit of " + maxSerialisedCharacters + " serialised characters for one request or initializer file", true);
    }

    /**
     * Counts one value of the example, failing once this run or its import total passes its limit;
     * also used for the copies an author example's {@code $ref}s expand into.
     */
    public void countNode() {
        addNodes(1);
    }

    /**
     * Counts {@code count} values at once, for a generator whose output costs more than one value
     * per element, failing once this run or its import total passes its limit.
     */
    public void countNodes(long count) {
        if (count < 0) {
            throw new IllegalArgumentException("count must not be negative");
        }
        addNodes(count);
    }

    private void addNodes(long count) {
        if (count > maxNodes - nodes) {
            nodes = maxNodes + 1;
            throw tooManyNodes();
        }
        nodes += count;
        if (importTotal != null) {
            importTotal.addNodes(count);
        }
    }

    /**
     * Counts {@code count} characters of the example, failing once this run or its import total passes
     * its limit; also used for the strings and keys an author example's {@code $ref}s expand into.
     */
    public void countCharacters(long count) {
        if (count > maxCharacters - characters) {
            characters = maxCharacters + 1;
            throw tooManyCharacters();
        }
        characters += count;
        if (importTotal != null) {
            importTotal.countCharacters(count);
        }
    }

    /**
     * Takes back values and characters counted for a generated value that was then discarded, as
     * when an enum member replaces it, here and in the import total.
     */
    void release(long count, long characterCount) {
        nodes -= count;
        characters -= characterCount;
        if (importTotal != null) {
            importTotal.release(count, characterCount);
        }
    }

    void recordReferenceCost(String reference, long nodesBefore, long charactersBefore) {
        if (referenceCosts == null) {
            referenceCosts = new HashMap<>();
        }
        referenceCosts.put(reference, new long[]{nodes - nodesBefore, characters - charactersBefore});
    }

    /**
     * Charges the cost of re-emitting a cached {@code $ref} example: the cached instance is shared, so
     * it costs no new heap, but it is serialised again wherever it is reused.
     */
    void chargeReferenceReuse(String reference) {
        long[] cost = referenceCosts != null ? referenceCosts.get(reference) : null;
        if (cost != null) {
            addNodes(cost[0]);
            countCharacters(cost[1]);
        }
    }

    private GeneratedExampleTooLargeException tooManyNodes() {
        return tooLarge(maxNodes + " values");
    }

    private GeneratedExampleTooLargeException tooManyCharacters() {
        return tooLarge(maxCharacters + " characters");
    }

    private GeneratedExampleTooLargeException tooLarge(String limit) {
        if (importScope) {
            return new GeneratedExampleTooLargeException("generated examples would be too large, together they exceed the limit of " + limit + " for one request or initializer file", true);
        }
        if (authorExampleScope) {
            return new GeneratedExampleTooLargeException("the specification's example expands too far through its references, past the limit of " + limit, false);
        }
        return new GeneratedExampleTooLargeException("generated example would be too large, it exceeds the limit of " + limit, false);
    }
}
