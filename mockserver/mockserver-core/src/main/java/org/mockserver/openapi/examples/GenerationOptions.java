package org.mockserver.openapi.examples;

import org.mockserver.configuration.Configuration;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-generation-run options controlling how {@link ExampleBuilder} produces example values
 * when the {@code generateRealisticExampleValues} configuration flag is enabled.
 *
 * <p>Two knobs are supported, both optional and backward-compatible:</p>
 * <ul>
 *   <li><b>seed</b> — a caller-chosen seed threaded into {@link SampleDataGenerator} so a given
 *       spec produces identical realistic output across runs; with realistic values off it seeds the
 *       {@code pattern} and {@code time} values. When {@code null} the generator falls back to its
 *       historic fixed seed (42).</li>
 *   <li><b>fieldOverrides</b> — a map of property name to fixed value. Whenever a schema property
 *       whose name matches a key is generated, the fixed value is emitted instead of a generated
 *       one. For example {@code {"userId": "system-user-123"}} pins every {@code userId} field.</li>
 * </ul>
 *
 * <p><b>Match semantics (v1):</b> overrides match by <em>leaf property name</em> — the map key is
 * compared against the property/JSON field name being generated, at any nesting depth. There is no
 * JSONPath or dotted-path matching in this version; a key of {@code userId} pins every property
 * named {@code userId} regardless of where it appears in the schema. This keeps the contract simple
 * and predictable; richer path matching can layer on later without breaking this behaviour.</p>
 *
 * <p>Overrides only take effect when there is no explicit {@code example} already declared on the
 * schema (an author-declared example always wins), and they apply whether or not realistic value
 * generation is enabled.</p>
 *
 * <p>The options also carry the output limits for a run ({@link GenerationBudget#DEFAULT_MAX_NODES}
 * values and {@link GenerationBudget#DEFAULT_MAX_CHARACTERS} characters by default).
 * {@link ExampleBuilder} calls {@link #forRun(GenerationOptions)} to get a copy holding a fresh
 * {@link GenerationBudget}, so one options instance can be shared by many runs.
 * {@link #forImport(GenerationOptions, GenerationBudget, Configuration)} adds a total shared by every run of one
 * OpenAPI import (the {@code maxOpenAPIImport*} configuration properties, by default {@link GenerationBudget#DEFAULT_MAX_IMPORT_NODES} values,
 * {@link GenerationBudget#DEFAULT_MAX_IMPORT_CHARACTERS} generated characters and
 * {@link GenerationBudget#DEFAULT_MAX_IMPORT_SERIALISED_CHARACTERS} kept serialised characters).</p>
 */
public class GenerationOptions {

    /**
     * Reserved key under which a caller may embed these options inside the
     * {@code operationsAndResponses} map of an OpenAPI import request. The value is a map with
     * optional {@code "seed"} (number), {@code "fieldOverrides"} (object) and {@code "realisticValues"}
     * (boolean) entries. The key is deliberately namespaced so it can never collide with a real
     * {@code operationId}.
     */
    public static final String OPERATIONS_KEY = "__generationOptions__";

    private final Long seed;
    private final Map<String, Object> fieldOverrides;
    private final Boolean realisticValues;
    private final long maxNodes;
    private final long maxCharacters;
    private final GenerationBudget budget;
    private final GenerationBudget importTotal;

    public GenerationOptions(Long seed, Map<String, Object> fieldOverrides) {
        this(seed, fieldOverrides, null);
    }

    public GenerationOptions(Long seed, Map<String, Object> fieldOverrides, Boolean realisticValues) {
        this(seed, fieldOverrides, realisticValues, GenerationBudget.DEFAULT_MAX_NODES, GenerationBudget.DEFAULT_MAX_CHARACTERS);
    }

    /**
     * @param maxNodes      the most values one generated example may contain
     * @param maxCharacters the most characters of string values and property names one generated example may contain
     */
    public GenerationOptions(Long seed, Map<String, Object> fieldOverrides, Boolean realisticValues, long maxNodes, long maxCharacters) {
        if (maxNodes < 1 || maxCharacters < 0) {
            throw new IllegalArgumentException("maxNodes must be at least 1 and maxCharacters must not be negative");
        }
        this.seed = seed;
        this.fieldOverrides = fieldOverrides == null || fieldOverrides.isEmpty()
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(fieldOverrides));
        this.realisticValues = realisticValues;
        this.maxNodes = maxNodes;
        this.maxCharacters = maxCharacters;
        this.budget = null;
        this.importTotal = null;
    }

    private GenerationOptions(GenerationOptions template, GenerationBudget budget, GenerationBudget importTotal) {
        this.seed = template.seed;
        this.fieldOverrides = template.fieldOverrides;
        this.realisticValues = template.realisticValues;
        this.maxNodes = template.maxNodes;
        this.maxCharacters = template.maxCharacters;
        this.budget = budget;
        this.importTotal = importTotal;
    }

    private static final GenerationOptions DEFAULTS = new GenerationOptions(null, (Map<String, Object>) null, null);

    /**
     * @return a copy of {@code options} (or of the defaults when {@code null}) holding a fresh
     * {@link GenerationBudget} for one generation run
     */
    public static GenerationOptions forRun(GenerationOptions options) {
        GenerationOptions template = options != null ? options : DEFAULTS;
        return new GenerationOptions(template, new GenerationBudget(template.maxNodes, template.maxCharacters, template.importTotal), template.importTotal);
    }

    /**
     * @return a copy of {@code options} (or of the defaults when {@code null}) whose runs all also charge one total
     * for the examples of one OpenAPI import
     * @param importTotal   a total from {@link GenerationBudget#newImportTotal(Configuration)} shared with other specs
     *                      of the same request, or {@code null} for a new one
     * @param configuration whose {@code maxOpenAPIImport*} limits a new total takes, or {@code null} for the static
     *                      configuration properties
     */
    public static GenerationOptions forImport(GenerationOptions options, GenerationBudget importTotal, Configuration configuration) {
        return new GenerationOptions(options != null ? options : DEFAULTS, null, importTotal != null ? importTotal : GenerationBudget.newImportTotal(configuration));
    }

    public static GenerationOptions forImport(GenerationOptions options, long maxImportNodes, long maxImportCharacters) {
        return forImport(options, maxImportNodes, maxImportCharacters, GenerationBudget.DEFAULT_MAX_IMPORT_SERIALISED_CHARACTERS);
    }

    public static GenerationOptions forImport(GenerationOptions options, long maxImportNodes, long maxImportCharacters, long maxImportSerialisedCharacters) {
        return new GenerationOptions(options != null ? options : DEFAULTS, null, GenerationBudget.importTotal(maxImportNodes, maxImportCharacters, maxImportSerialisedCharacters));
    }

    /**
     * @return the import total these options charge, or {@code null} when they are not part of an import
     */
    public GenerationBudget getImportTotal() {
        return importTotal;
    }

    /**
     * @return the most serialised characters one generated example may have: the per-example limit, or
     * what is left of the import total when that is smaller
     */
    public long maxSerialisedCharacters() {
        long perExample = GenerationBudget.maxSerialisedCharacters(maxCharacters);
        return importTotal != null ? Math.min(perExample, importTotal.remainingSerialisedCharacters()) : perExample;
    }

    /**
     * Charges a serialised example the import keeps (a body, header, parameter value or author example)
     * to the import total, failing the import once the total is passed; a no-op outside an import.
     *
     * @return {@code value}
     */
    public static String keep(GenerationOptions options, String value) {
        if (options != null && options.importTotal != null && value != null) {
            options.importTotal.keepSerialised(value.length());
        }
        return value;
    }

    /**
     * @return a budget for how far one author example (one written in the spec) may expand: its
     * {@code $ref}s and reused schemas are copied, so the copies count against the per-example limits
     * and the import total, but the example as written does not
     */
    public GenerationBudget authorExampleBudget() {
        return GenerationBudget.authorExample(maxNodes, maxCharacters, importTotal);
    }

    GeneratedExampleTooLargeException serialisedTooLarge(long limit) {
        if (importTotal != null && importTotal.remainingSerialisedCharacters() < GenerationBudget.maxSerialisedCharacters(maxCharacters)) {
            return importTotal.tooManySerialisedCharacters();
        }
        return new GeneratedExampleTooLargeException("generated example would be too large, its serialised form exceeds the limit of " + limit + " characters");
    }

    GeneratedExampleTooLargeException authorSerialisedTooLarge(long limit) {
        if (importTotal != null && importTotal.remainingSerialisedCharacters() < GenerationBudget.maxSerialisedCharacters(maxCharacters)) {
            return importTotal.tooManySerialisedCharacters();
        }
        return new GeneratedExampleTooLargeException("the specification's example would be too large, its serialised form exceeds the limit of " + limit + " characters");
    }

    /**
     * @return the budget of the run these options were created for by {@link #forRun(GenerationOptions)},
     * or {@code null} for options that are not bound to a run
     */
    public GenerationBudget getBudget() {
        return budget;
    }

    /**
     * @return the generator for the {@code pattern} and {@code time} values of a run whose realistic values are off,
     * seeded with {@link #getSeed()} or the historic fixed seed (42) when the run first asks, so a schema and seed give
     * the same values in every run. It comes from {@link SampleDataGeneratorPool#SHARED}, reseeded, so a run allocates
     * none when one is pooled, and it is the run's alone until {@link #endRun()} gives it back: a run that starts on
     * the same thread meanwhile takes another, so it cannot move this run's values.
     */
    SampleDataGenerator placeholderPatternGenerator() {
        if (budget == null) {
            throw new IllegalStateException("options not bound to a run have no generator");
        }
        if (budget.placeholderGenerator == null) {
            budget.placeholderGenerator = SampleDataGeneratorPool.SHARED.take(seed != null ? seed : SampleDataGenerator.FIXED_SEED);
        }
        return budget.placeholderGenerator;
    }

    /**
     * Ends the run these options were created for, giving its placeholder generator, if it took one, back to the pool.
     */
    void endRun() {
        if (budget != null && budget.placeholderGenerator != null) {
            SampleDataGenerator generator = budget.placeholderGenerator;
            // cleared first, so a second call cannot give one generator to two runs
            budget.placeholderGenerator = null;
            SampleDataGeneratorPool.SHARED.giveBack(generator);
        }
    }

    public long getMaxNodes() {
        return maxNodes;
    }

    public long getMaxCharacters() {
        return maxCharacters;
    }

    /**
     * @return the caller-chosen seed, or {@code null} to use the historic fixed seed (42)
     */
    public Long getSeed() {
        return seed;
    }

    /**
     * @return an explicit per-run choice of whether to generate realistic (Datafaker) example values,
     *         or {@code null} to defer to the global {@code generateRealisticExampleValues} configuration
     *         default. Threading this decision through the options (rather than reading the global deep in
     *         generation) lets callers — and tests — drive realistic generation without mutating shared
     *         process-wide state.
     */
    public Boolean getRealisticValues() {
        return realisticValues;
    }

    public Map<String, Object> getFieldOverrides() {
        return fieldOverrides;
    }

    public boolean hasFieldOverrides() {
        return !fieldOverrides.isEmpty();
    }

    /**
     * @param propertyName the leaf property/field name currently being generated
     * @return {@code true} if a fixed override value is registered for that exact property name
     */
    public boolean hasOverrideFor(String propertyName) {
        return propertyName != null && fieldOverrides.containsKey(propertyName);
    }

    public Object getOverride(String propertyName) {
        return propertyName == null ? null : fieldOverrides.get(propertyName);
    }

    /**
     * Builds a {@link GenerationOptions} from the reserved {@link #OPERATIONS_KEY} entry of an
     * OpenAPI import {@code operationsAndResponses} map, or {@code null} if none is present.
     */
    @SuppressWarnings("unchecked")
    public static GenerationOptions fromOperationsMap(Map<String, Object> operationsAndResponses) {
        if (operationsAndResponses == null) {
            return null;
        }
        Object raw = operationsAndResponses.get(OPERATIONS_KEY);
        if (!(raw instanceof Map)) {
            return null;
        }
        Map<String, Object> options = (Map<String, Object>) raw;
        Long seed = null;
        Object seedValue = options.get("seed");
        if (seedValue instanceof Number number) {
            seed = number.longValue();
        } else if (seedValue instanceof String string && !string.isBlank()) {
            try {
                seed = Long.parseLong(string.trim());
            } catch (NumberFormatException ignored) {
                // leave seed null — fall back to default
            }
        }
        Map<String, Object> fieldOverrides = null;
        Object overridesValue = options.get("fieldOverrides");
        if (overridesValue instanceof Map) {
            fieldOverrides = (Map<String, Object>) overridesValue;
        }
        // Optional explicit realistic-value choice for this run; null leaves the decision to the
        // global generateRealisticExampleValues configuration default.
        Boolean realisticValues = null;
        Object realisticValue = options.get("realisticValues");
        if (realisticValue instanceof Boolean bool) {
            realisticValues = bool;
        } else if (realisticValue instanceof String string && !string.isBlank()) {
            realisticValues = Boolean.parseBoolean(string.trim());
        }
        if (seed == null && (fieldOverrides == null || fieldOverrides.isEmpty()) && realisticValues == null) {
            return null;
        }
        return new GenerationOptions(seed, fieldOverrides, realisticValues);
    }
}
