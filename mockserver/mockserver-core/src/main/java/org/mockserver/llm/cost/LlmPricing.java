package org.mockserver.llm.cost;

import org.mockserver.model.Provider;

import java.math.BigDecimal;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Estimated cost calculation for LLM API usage.
 *
 * <p>A pure lookup over a pricing table keyed on (provider, model) with
 * input/output rates in USD per million tokens. Returns {@code null} for an
 * unknown model so callers can distinguish "free/known-zero" from "unpriceable".
 *
 * <p>The tables hold chat rates only, so an embedding model id resolves to
 * {@code null} even when a chat prefix matches it (codestral-embed would
 * otherwise bill at codestral's rate). Ollama stays flat free.
 *
 * <p><strong>Companion dashboard pricing table</strong>
 * {@code mockserver-ui/src/lib/llmPricing.ts} maintains a parallel table with
 * the same prefix-walk semantics, and is kept in sync with this table. A
 * UI-side drift guard ({@code mockserver-ui/src/__tests__/llmPricing.test.ts})
 * snapshots the expected prefixes and rates and fails if the dashboard table
 * drifts from them, so when refreshing rates update both tables together and
 * update that test's canonical snapshot to match.
 *
 * <p><strong>Pricing source / freshness:</strong> rates are public provider
 * list prices captured 2026-06 (newer families) / 2025-Q4 (original entries).
 * They WILL drift — treat any total as an estimate, not an invoice. Sources:
 * Anthropic (anthropic.com/pricing), OpenAI (openai.com/api/pricing),
 * Gemini (ai.google.dev/pricing), Vertex AI (cloud.google.com/vertex-ai/generative-ai/pricing).
 */
public final class LlmPricing {

    /**
     * The cheapest model in a provider's pricing table — its prefix label and
     * blended (input+output per-million) rate. Returned by {@link #cheapestModel(Provider)}
     * so a caller can suggest a smaller model for trivial work.
     */
    public static final class ModelOption {
        private final String label;
        private final double blendedPerMillion;

        public ModelOption(String label, double blendedPerMillion) {
            this.label = label;
            this.blendedPerMillion = blendedPerMillion;
        }

        public String getLabel() {
            return label;
        }

        public double getBlendedPerMillion() {
            return blendedPerMillion;
        }
    }

    /** Input/output list price in USD per million tokens. */
    public static final class PricingEntry {
        private final double inputPerMillion;
        private final double outputPerMillion;
        private final boolean approximate;

        public PricingEntry(double inputPerMillion, double outputPerMillion) {
            this(inputPerMillion, outputPerMillion, false);
        }

        public PricingEntry(double inputPerMillion, double outputPerMillion, boolean approximate) {
            this.inputPerMillion = inputPerMillion;
            this.outputPerMillion = outputPerMillion;
            this.approximate = approximate;
        }

        public double getInputPerMillion() {
            return inputPerMillion;
        }

        public double getOutputPerMillion() {
            return outputPerMillion;
        }

        /**
         * True when these rates are an admitted placeholder / approximation (e.g. gpt-5*
         * mapped to the nearest known tier) rather than a verified provider list price. Any
         * cost derived from an approximate rate must be presented as an estimate, not fact.
         */
        public boolean isApproximate() {
            return approximate;
        }
    }

    // Prefix-keyed tables. The lookup walks each list in order and uses the
    // first entry whose key is a prefix of the model id (case-insensitive), so
    // MORE-SPECIFIC PREFIXES MUST COME FIRST (e.g. gpt-4o-mini before gpt-4o,
    // otherwise every gpt-4o-mini model would silently bill at gpt-4o's rate).
    private static final List<Map.Entry<String, PricingEntry>> ANTHROPIC_PRICING = Arrays.asList(
        // Current Claude families (public list prices, anthropic.com/pricing, captured
        // 2026-06). More-specific dotted prefixes (claude-opus-4-8) come before the
        // generic claude-opus-4 so they win the prefix walk.
        entry("claude-fable-5", new PricingEntry(10.0, 50.0)),
        entry("claude-opus-4-8", new PricingEntry(5.0, 25.0)),
        entry("claude-opus-4-7", new PricingEntry(5.0, 25.0)),
        entry("claude-opus-4-6", new PricingEntry(5.0, 25.0)),
        entry("claude-opus-4-5", new PricingEntry(5.0, 25.0)),
        entry("claude-sonnet-4-6", new PricingEntry(3.0, 15.0)),
        entry("claude-sonnet-4-5", new PricingEntry(3.0, 15.0)),
        entry("claude-haiku-4-5", new PricingEntry(1.0, 5.0)),
        // Original Claude 4.0/4.1 families (claude-opus-4-0/4-1, claude-sonnet-4-0).
        entry("claude-opus-4", new PricingEntry(15.0, 75.0)),
        entry("claude-sonnet-4", new PricingEntry(3.0, 15.0)),
        entry("claude-haiku-4", new PricingEntry(0.8, 4.0))
    );

    private static final List<Map.Entry<String, PricingEntry>> OPENAI_PRICING = Arrays.asList(
        // gpt-4o-mini before gpt-4o (prefix walk). gpt-4.1 family: list prices
        // captured 2026-06 (openai.com/api/pricing).
        entry("gpt-4o-mini", new PricingEntry(0.15, 0.6)),
        entry("gpt-4o", new PricingEntry(2.5, 10.0)),
        entry("gpt-4.1-mini", new PricingEntry(0.4, 1.6)),
        entry("gpt-4.1-nano", new PricingEntry(0.1, 0.4)),
        entry("gpt-4.1", new PricingEntry(2.0, 8.0)),
        // o-series reasoning models. o4-mini / o3-mini before o3 in the walk.
        entry("o4-mini", new PricingEntry(1.1, 4.4)),
        entry("o3-mini", new PricingEntry(1.1, 4.4)),
        entry("o3", new PricingEntry(15.0, 60.0)),
        // APPROXIMATE: gpt-5* prices are NOT verified here — mapped to the nearest
        // known tier (gpt-4o flagship / gpt-4o-mini cheap tier) as a placeholder so a
        // recognised model resolves to SOMETHING rather than null. Confirm against the
        // provider price list before relying on these figures.
        entry("gpt-5-mini", new PricingEntry(0.15, 0.6, true)),   // ~gpt-4o-mini tier (approx, TBC)
        entry("gpt-5-nano", new PricingEntry(0.15, 0.6, true)),   // ~gpt-4o-mini tier (approx, TBC)
        entry("gpt-5", new PricingEntry(2.5, 10.0, true))         // ~gpt-4o flagship tier (approx, TBC)
    );

    private static final List<Map.Entry<String, PricingEntry>> GEMINI_PRICING = Arrays.asList(
        // gemini-2.5 families: list prices captured 2026-06 (ai.google.dev/pricing).
        // More-specific 2.5-flash-lite before 2.5-flash before 2.5-pro in the walk.
        entry("gemini-2.5-flash-lite", new PricingEntry(0.1, 0.4)),
        entry("gemini-2.5-flash", new PricingEntry(0.3, 2.5)),
        entry("gemini-2.5-pro", new PricingEntry(1.25, 10.0)),
        entry("gemini-2.0-flash-lite", new PricingEntry(0.075, 0.3)),
        entry("gemini-2.0-flash", new PricingEntry(0.1, 0.4))
    );

    // Ollama is always free (local models).
    private static final PricingEntry OLLAMA_PRICING = new PricingEntry(0.0, 0.0);

    // --- OpenAI-chat-compatible providers ---
    // These are public list prices for OpenAI-compatible providers, captured 2026-06.
    // They are marked APPROXIMATE (isApproximate() == true) because these providers
    // revise prices frequently and MockServer does not verify them per-release — treat
    // any derived cost as an estimate, not an invoice. More-specific prefixes come
    // first so the prefix walk resolves the right tier.
    private static final List<Map.Entry<String, PricingEntry>> MISTRAL_PRICING = Arrays.asList(
        // mistral.ai/pricing (approx). mistral-large ~ flagship, mistral-small ~ cheap tier.
        entry("mistral-large", new PricingEntry(2.0, 6.0, true)),
        entry("mistral-medium", new PricingEntry(0.4, 2.0, true)),
        entry("mistral-small", new PricingEntry(0.1, 0.3, true)),
        entry("codestral", new PricingEntry(0.3, 0.9, true)),
        entry("ministral-8b", new PricingEntry(0.1, 0.1, true)),
        entry("ministral-3b", new PricingEntry(0.04, 0.04, true)),
        entry("open-mistral-nemo", new PricingEntry(0.15, 0.15, true))
    );

    private static final List<Map.Entry<String, PricingEntry>> XAI_PRICING = Arrays.asList(
        // x.ai/api (approx). grok-3-mini before grok-3 in the prefix walk.
        entry("grok-4", new PricingEntry(3.0, 15.0, true)),
        entry("grok-3-mini", new PricingEntry(0.3, 0.5, true)),
        entry("grok-3", new PricingEntry(3.0, 15.0, true)),
        entry("grok-2", new PricingEntry(2.0, 10.0, true)),
        entry("grok-beta", new PricingEntry(5.0, 15.0, true))
    );

    private static final List<Map.Entry<String, PricingEntry>> DEEPSEEK_PRICING = Arrays.asList(
        // deepseek.com/pricing (approx). deepseek-reasoner (R1) vs deepseek-chat (V3).
        entry("deepseek-reasoner", new PricingEntry(0.55, 2.19, true)),
        entry("deepseek-chat", new PricingEntry(0.27, 1.1, true))
    );

    private static final List<Map.Entry<String, PricingEntry>> GROQ_PRICING = Arrays.asList(
        // groq.com/pricing (approx) — Groq serves open-weight models at its own rates.
        // llama-3.3-70b / llama-3.1-8b before the generic llama fallbacks.
        entry("llama-3.3-70b", new PricingEntry(0.59, 0.79, true)),
        entry("llama-3.1-8b", new PricingEntry(0.05, 0.08, true)),
        entry("llama-3.1-70b", new PricingEntry(0.59, 0.79, true)),
        entry("llama-3.1-405b", new PricingEntry(1.79, 1.79, true)),
        entry("mixtral-8x7b", new PricingEntry(0.24, 0.24, true)),
        entry("gemma2-9b", new PricingEntry(0.2, 0.2, true))
    );

    // Vertex AI's OpenAI-compatible endpoint names a model "<publisher>/<model>" and bills at
    // Vertex AI's own list prices (cloud.google.com/vertex-ai/generative-ai/pricing, captured
    // 2026-10). Only families the vendor tables above already price are listed; gemini-2.0-flash
    // is the one Gemini rate that differs from the Gemini API's. Llama keys keep "-maas" so a
    // self-deployed or other gateway's "meta/llama-…" is not billed at the managed rate.
    // A native Gemini call on a Vertex AI host is priced from VERTEX_GEMINI_PRICING too.
    private static final List<Map.Entry<String, PricingEntry>> VERTEX_GEMINI_PRICING = Arrays.asList(
        entry("gemini-2.5-flash-lite", new PricingEntry(0.1, 0.4)),
        entry("gemini-2.5-flash", new PricingEntry(0.3, 2.5)),
        entry("gemini-2.5-pro", new PricingEntry(1.25, 10.0)),
        entry("gemini-2.0-flash-lite", new PricingEntry(0.075, 0.3)),
        entry("gemini-2.0-flash", new PricingEntry(0.15, 0.6))
    );

    private static final List<Map.Entry<String, PricingEntry>> VERTEX_LLAMA_PRICING = Arrays.asList(
        entry("llama-3.3-70b-instruct-maas", new PricingEntry(0.72, 0.72))
    );

    private LlmPricing() {
    }

    /** A token for where the rates come from: MockServer's built-in table of provider list prices. */
    public static final String PRICE_SOURCE = "BUILT_IN";
    /** The month of the table's most recent capture, as an ISO 8601 year and month. */
    public static final String PRICES_AS_OF = "2026-10";

    // what may follow a table prefix in a model id that is still that model: a date, a version, an alias
    private static final Pattern EXACT_SUFFIX = Pattern.compile("(?:-(?:\\d{8}|\\d{4}-\\d{2}-\\d{2}|latest|\\d{3}|v\\d+(?::\\d+)?|[01]))*(?:@[a-z0-9._-]+)?");
    private static final List<List<Map.Entry<String, PricingEntry>>> ALL_TABLES = Arrays.asList(ANTHROPIC_PRICING, OPENAI_PRICING, GEMINI_PRICING,
        MISTRAL_PRICING, XAI_PRICING, DEEPSEEK_PRICING, GROQ_PRICING, VERTEX_GEMINI_PRICING, VERTEX_LLAMA_PRICING);
    // above this many prompt tokens a model may be billed at long-context rates the table does not hold
    static final long LONG_CONTEXT_TOKENS = 200_000L;
    // Anthropic API entries billed at one rate at any prompt length: "Claude 4.6 and later models (except Claude
    // Haiku 5.5) ... include the full 1M token context window at standard pricing", platform.claude.com/docs/en/
    // about-claude/pricing#long-context-pricing, checked 2027-01-01. Bedrock and Vertex AI set their own prices.
    private static final Set<String> ANTHROPIC_FLAT_AT_ANY_LENGTH = Set.of(
        "claude-fable-5", "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-4-6");

    /**
     * Prompt-cache rates as multiples of a model's input rate. Anthropic (and Claude on Bedrock) bills a cache write at
     * 1.25 times the input rate for a 5-minute cache and 2 times for a 1-hour one, and a cache read at 0.025 to 0.1 times, and
     * counts neither in its input tokens. OpenAI and Gemini count cached tokens in their input tokens and bill them at
     * the input rate or less; they report no cache writes this table can price.
     */
    public static final class CacheRates {
        private final BigDecimal writeLow;
        private final BigDecimal writeHigh;
        private final BigDecimal readLow;
        private final BigDecimal readHigh;
        private final boolean inputIncludesCachedTokens;

        CacheRates(BigDecimal writeLow, BigDecimal writeHigh, BigDecimal readLow, BigDecimal readHigh, boolean inputIncludesCachedTokens) {
            this.writeLow = writeLow;
            this.writeHigh = writeHigh;
            this.readLow = readLow;
            this.readHigh = readHigh;
            this.inputIncludesCachedTokens = inputIncludesCachedTokens;
        }

        /** The least a cache-write token costs, as a multiple of the input rate; null when not known. */
        public BigDecimal getWriteLow() {
            return writeLow;
        }

        /** The most a cache-write token costs, as a multiple of the input rate; null when not known. */
        public BigDecimal getWriteHigh() {
            return writeHigh;
        }

        public BigDecimal getReadLow() {
            return readLow;
        }

        public BigDecimal getReadHigh() {
            return readHigh;
        }

        /** Whether the provider's input token count already includes the cached tokens. */
        public boolean isInputIncludesCachedTokens() {
            return inputIncludesCachedTokens;
        }
    }

    // a cache read is 0.025 to 0.1 times the input rate, by model
    private static final CacheRates ANTHROPIC_CACHE = new CacheRates(new BigDecimal("1.25"), new BigDecimal("2"), new BigDecimal("0.025"), new BigDecimal("0.1"), false);
    private static final CacheRates INPUT_INCLUDES_CACHE = new CacheRates(null, null, BigDecimal.ZERO, BigDecimal.ONE, true);

    /**
     * The provider's prompt-cache rates, or null when its cache billing is not known (a router passes on its
     * upstream's, which it may count in its prompt tokens).
     */
    public static CacheRates cacheRates(Provider provider) {
        if (provider == null) {
            return null;
        }
        switch (provider) {
            case ANTHROPIC:
            case BEDROCK:
                return ANTHROPIC_CACHE;
            case OPENROUTER:
            case ORCAROUTER:
                return null;
            default:
                return INPUT_INCLUDES_CACHE;
        }
    }

    /**
     * The least and the most a call can have cost, in exact decimals, or null when the model has no price.
     */
    public static final class CostRange {
        private final BigDecimal low;
        private final BigDecimal high;
        private final String approximateReason;
        private final String unboundedReason;

        CostRange(BigDecimal low, BigDecimal high, String approximateReason, String unboundedReason) {
            this.low = low;
            this.high = high;
            this.approximateReason = approximateReason;
            this.unboundedReason = unboundedReason;
        }

        public BigDecimal getLow() {
            return low;
        }

        /** The most the call can have cost; null when no upper bound is known ({@link #getUnboundedReason()}). */
        public BigDecimal getHigh() {
            return high;
        }

        /** Why the rate is an estimate and not a list price; null when it is a list price. */
        public String getApproximateReason() {
            return approximateReason;
        }

        public String getUnboundedReason() {
            return unboundedReason;
        }
    }

    /**
     * The cost of one call as a range, or null when the model has no price. The range covers prompt-cache tokens at
     * {@link #cacheRates(Provider)}; it has no upper bound when cache writes have no known rate, or when the prompt
     * passes {@link #longContextThresholdTokens(Provider, String, boolean)}.
     *
     * @param vertexAiHost whether the call was sent to Vertex AI, whose Gemini rates differ; true as well for a Claude
     *                     call not known to have gone to the Anthropic API, so the API's flat long-context rates do not apply
     */
    public static CostRange costRangeUsd(Provider provider, String model, boolean vertexAiHost, long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens) {
        PricingEntry rates = vertexAiHost ? getVertexAiPricing(provider, model) : getPricing(provider, model);
        if (rates == null) {
            return null;
        }
        BigDecimal input = BigDecimal.valueOf(rates.getInputPerMillion()).movePointLeft(6);
        BigDecimal output = BigDecimal.valueOf(rates.getOutputPerMillion()).movePointLeft(6);
        BigDecimal base = input.multiply(BigDecimal.valueOf(inputTokens)).add(output.multiply(BigDecimal.valueOf(outputTokens)));
        BigDecimal low = base;
        BigDecimal high = base;
        String unbounded = null;
        CacheRates cache = cacheRates(provider);
        if (cache == null) {
            if (cacheReadTokens > 0 || cacheWriteTokens > 0) {
                unbounded = "the price table does not hold " + provider + "'s prompt-cache rates";
            }
        } else if (cache.isInputIncludesCachedTokens()) {
            BigDecimal cached = input.multiply(BigDecimal.valueOf(Math.min(cacheReadTokens, inputTokens)));
            low = low.subtract(cached.multiply(BigDecimal.ONE.subtract(cache.getReadLow())));
            high = high.subtract(cached.multiply(BigDecimal.ONE.subtract(cache.getReadHigh())));
            if (cacheWriteTokens > 0) {
                unbounded = "the price table holds no cache-write rate for " + provider;
            }
        } else {
            BigDecimal reads = input.multiply(BigDecimal.valueOf(cacheReadTokens));
            BigDecimal writes = input.multiply(BigDecimal.valueOf(cacheWriteTokens));
            low = low.add(reads.multiply(cache.getReadLow())).add(writes.multiply(cache.getWriteLow()));
            high = high.add(reads.multiply(cache.getReadHigh())).add(writes.multiply(cache.getWriteHigh()));
        }
        Long threshold = longContextThresholdTokens(provider, model, vertexAiHost);
        long prompt = inputTokens + (cache != null && !cache.isInputIncludesCachedTokens() ? cacheReadTokens + cacheWriteTokens : 0);
        if (threshold != null && prompt > threshold && unbounded == null) {
            unbounded = "the prompt of " + prompt + " tokens passes " + threshold + ", and the price table does not record that " + model
                + " is billed at one rate at any prompt length";
        }
        String approximate = null;
        if (rates.isApproximate()) {
            approximate = "the price table marks its rate for " + model + " as approximate";
        } else if (provider != Provider.OLLAMA && !isExactMatch(model, rates)) {
            approximate = "the price table has no entry for " + model + " itself, only for a model whose name it starts with";
        }
        return new CostRange(low, unbounded == null ? high : null, approximate, unbounded);
    }

    /**
     * Whether a model id names the table entry it was priced at exactly, allowing a date, version or alias after the
     * entry's prefix, rather than only starting with it (o3-pro is not o3).
     */
    static boolean isExactMatch(String model, PricingEntry entry) {
        if (model == null) {
            return false;
        }
        String id = model.toLowerCase(Locale.ROOT);
        id = id.substring(id.lastIndexOf('/') + 1).replaceFirst("^anthropic\\.", "");
        for (List<Map.Entry<String, PricingEntry>> table : ALL_TABLES) {
            for (Map.Entry<String, PricingEntry> candidate : table) {
                if (candidate.getValue() == entry && id.startsWith(candidate.getKey())) {
                    return EXACT_SUFFIX.matcher(id.substring(candidate.getKey().length())).matches();
                }
            }
        }
        return false;
    }

    /**
     * The prompt size above which the table cannot price a call, or null when the model is billed at one rate at any
     * prompt length. Every model has the threshold unless its provider's pricing page says its rate is flat.
     */
    public static Long longContextThresholdTokens(Provider provider, String model, boolean vertexAiHost) {
        if (provider == Provider.OLLAMA) {
            return null;
        }
        if (provider == Provider.ANTHROPIC && !vertexAiHost && model != null) {
            String id = model.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, PricingEntry> candidate : ANTHROPIC_PRICING) {
                if (id.startsWith(candidate.getKey())) {
                    return ANTHROPIC_FLAT_AT_ANY_LENGTH.contains(candidate.getKey()) ? null : LONG_CONTEXT_TOKENS;
                }
            }
        }
        return LONG_CONTEXT_TOKENS;
    }

    private static Map.Entry<String, PricingEntry> entry(String prefix, PricingEntry pricing) {
        return new SimpleImmutableEntry<>(prefix, pricing);
    }

    private static PricingEntry findPricing(List<Map.Entry<String, PricingEntry>> table, String model) {
        if (model == null) {
            return null;
        }
        String lower = model.toLowerCase();
        if (isEmbeddingModel(lower)) {
            return null;
        }
        for (Map.Entry<String, PricingEntry> e : table) {
            if (lower.startsWith(e.getKey().toLowerCase())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** True when a name segment starts with "embed" (codestral-embed, text-embedding-3-small). */
    private static boolean isEmbeddingModel(String lowerModel) {
        for (String segment : lowerModel.split("[^a-z0-9]+")) {
            if (segment.startsWith("embed")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Look up pricing for a provider and model, or {@code null} if unrecognised.
     */
    public static PricingEntry getPricing(Provider provider, String model) {
        if (provider == null) {
            return null;
        }
        switch (provider) {
            case ANTHROPIC:
                return findPricing(ANTHROPIC_PRICING, model);
            case BEDROCK:
                // Bedrock Anthropic model ids look like "anthropic.claude-sonnet-4-…".
                return findPricing(ANTHROPIC_PRICING, model == null ? null : model.replaceFirst("^anthropic\\.", ""));
            case OPENAI:
            case OPENAI_RESPONSES:
                // no OpenAI model id has a "<publisher>/" prefix; Vertex AI's OpenAI-compatible endpoint does
                if (vendorPrefix(model) != null) {
                    return vertexPublisherPricing(model);
                }
                return findPricing(OPENAI_PRICING, model);
            case AZURE_OPENAI:
                // Azure OpenAI uses user-defined deployment names rather than canonical
                // model ids, so this returns null for most real Azure deployments.
                return findPricing(OPENAI_PRICING, model);
            case GEMINI:
                return findPricing(GEMINI_PRICING, model);
            case OLLAMA:
                return OLLAMA_PRICING;
            case MISTRAL:
                return findPricing(MISTRAL_PRICING, model);
            case XAI:
                return findPricing(XAI_PRICING, model);
            case DEEPSEEK:
                return findPricing(DEEPSEEK_PRICING, model);
            case GROQ:
                return findPricing(GROQ_PRICING, model);
            case OPENROUTER:
                // OpenRouter fronts many upstream models with vendor-prefixed ids
                // (e.g. "openai/gpt-4o", "anthropic/claude-sonnet-4", "google/gemini-2.5-pro").
                // Route to the underlying vendor's table by stripping the prefix, so the
                // pass-through price is approximated. Unknown/unprefixed ids resolve to null.
                return openRouterPricing(model);
            case ORCAROUTER:
                // OrcaRouter also fronts many upstream models with vendor-prefixed ids
                // (e.g. "anthropic/claude-sonnet-5", "anthropic/claude-opus-5"), so it uses
                // the same prefix-stripping approximation as OpenRouter.
                return openRouterPricing(model);
            default:
                return null;
        }
    }

    /**
     * Approximate OpenRouter pricing by routing a vendor-prefixed model id
     * ({@code <vendor>/<model>}) to the underlying vendor's pricing table. Returns
     * {@code null} for an unrecognised vendor prefix or a bare (unprefixed) id.
     */
    private static PricingEntry openRouterPricing(String model) {
        String vendor = vendorPrefix(model);
        if (vendor == null) {
            return null;
        }
        String rest = afterVendor(model);
        switch (vendor) {
            case "openai":
                return findPricing(OPENAI_PRICING, rest);
            case "anthropic":
                return findPricing(ANTHROPIC_PRICING, rest);
            case "google":
                return findPricing(GEMINI_PRICING, rest);
            case "mistralai":
            case "mistral":
                return findPricing(MISTRAL_PRICING, rest);
            case "x-ai":
            case "xai":
                return findPricing(XAI_PRICING, rest);
            case "deepseek":
                return findPricing(DEEPSEEK_PRICING, rest);
            default:
                return null;
        }
    }

    /**
     * The lower-cased vendor of a {@code <vendor>/<model>} id, or {@code null} for a bare
     * id or one with an empty vendor or model part.
     */
    private static String vendorPrefix(String model) {
        if (model == null) {
            return null;
        }
        int slash = model.indexOf('/');
        if (slash <= 0 || slash == model.length() - 1) {
            return null;
        }
        return model.substring(0, slash).toLowerCase();
    }

    /**
     * The model part of a {@code <vendor>/<model>} id, cut at the slash of the original string:
     * lower-casing can change the vendor's length (U+0130 becomes two characters).
     */
    private static String afterVendor(String model) {
        return model.substring(model.indexOf('/') + 1);
    }

    /**
     * The Vertex AI table for a publisher on the OpenAI-compatible endpoint, or {@code null}
     * when MockServer has no Vertex AI price for that publisher's models.
     */
    private static List<Map.Entry<String, PricingEntry>> vertexPublisherTable(String publisher) {
        if ("google".equals(publisher)) {
            return VERTEX_GEMINI_PRICING;
        }
        if ("meta".equals(publisher)) {
            return VERTEX_LLAMA_PRICING;
        }
        return null;
    }

    /**
     * Price a {@code <publisher>/<model>} id from Vertex AI's OpenAI-compatible endpoint. A
     * trailing {@code @version} is not stripped, because the prefix walk already ignores it.
     */
    private static PricingEntry vertexPublisherPricing(String model) {
        String publisher = vendorPrefix(model);
        List<Map.Entry<String, PricingEntry>> table = vertexPublisherTable(publisher);
        return table == null ? null : findPricing(table, afterVendor(model));
    }

    /**
     * Estimate the cost in USD for a provider, model, and token counts.
     *
     * @return the estimated cost in USD, or {@code null} if the model is
     * unknown. Returns {@code 0.0} for zero tokens on a known (priced) model.
     */
    public static Double estimateCostUsd(Provider provider, String model, long inputTokens, long outputTokens) {
        return costUsd(getPricing(provider, model), inputTokens, outputTokens);
    }

    /**
     * Pricing for a call sent to a Vertex AI host: a native Gemini call is billed at Vertex AI's
     * Gemini rates, any other provider as {@link #getPricing(Provider, String)} prices it.
     */
    public static PricingEntry getVertexAiPricing(Provider provider, String model) {
        if (provider == Provider.GEMINI) {
            return findPricing(VERTEX_GEMINI_PRICING, model);
        }
        return getPricing(provider, model);
    }

    /**
     * {@link #estimateCostUsd(Provider, String, long, long)} for a call sent to a Vertex AI host,
     * priced by {@link #getVertexAiPricing(Provider, String)}.
     */
    public static Double estimateVertexAiCostUsd(Provider provider, String model, long inputTokens, long outputTokens) {
        return costUsd(getVertexAiPricing(provider, model), inputTokens, outputTokens);
    }

    private static Double costUsd(PricingEntry pricing, long inputTokens, long outputTokens) {
        if (pricing == null) {
            return null;
        }
        if (inputTokens == 0 && outputTokens == 0) {
            return 0.0;
        }
        return (inputTokens / 1_000_000.0) * pricing.getInputPerMillion()
            + (outputTokens / 1_000_000.0) * pricing.getOutputPerMillion();
    }

    /**
     * True when the provider/model resolves to an admitted-placeholder / approximate rate
     * (e.g. gpt-5*), so any cost derived from it must be flagged as an estimate rather than
     * fact. False for an unpriced model (no entry) or a verified list price.
     */
    public static boolean isApproximateRate(Provider provider, String model) {
        PricingEntry pricing = getPricing(provider, model);
        return pricing != null && pricing.isApproximate();
    }

    /**
     * Return the provider's pricing table, or {@code null} when the provider has
     * no prefix table (OLLAMA flat-free, AZURE deployment names, unknown).
     */
    private static List<Map.Entry<String, PricingEntry>> tableFor(Provider provider) {
        if (provider == null) {
            return null;
        }
        switch (provider) {
            case ANTHROPIC:
            case BEDROCK:
                return ANTHROPIC_PRICING;
            case OPENAI:
            case OPENAI_RESPONSES:
                return OPENAI_PRICING;
            case GEMINI:
                return GEMINI_PRICING;
            case MISTRAL:
                return MISTRAL_PRICING;
            case XAI:
                return XAI_PRICING;
            case DEEPSEEK:
                return DEEPSEEK_PRICING;
            case GROQ:
                return GROQ_PRICING;
            default:
                // AZURE_OPENAI (deployment names), OLLAMA (flat free), OPENROUTER
                // (per-model pass-through, no single table), unknown.
                return null;
        }
    }

    /**
     * The cheapest model in the provider's pricing table by blended
     * (input+output per-million) rate, or {@code null} for OLLAMA / unknown /
     * tableless providers. Deterministic: ties resolve to the first table entry.
     */
    public static ModelOption cheapestModel(Provider provider) {
        return cheapestIn(tableFor(provider));
    }

    /**
     * The cheapest model a call on {@code model} could move to without changing vendor: for a
     * {@code <publisher>/<model>} id on Vertex AI's OpenAI-compatible endpoint, the cheapest in
     * that publisher's Vertex AI table (or {@code null}); otherwise {@link #cheapestModel(Provider)}.
     */
    public static ModelOption cheapestModel(Provider provider, String model) {
        if ((provider == Provider.OPENAI || provider == Provider.OPENAI_RESPONSES) && vendorPrefix(model) != null) {
            return cheapestIn(vertexPublisherTable(vendorPrefix(model)));
        }
        return cheapestModel(provider);
    }

    /**
     * {@link #cheapestModel(Provider, String)} for a call sent to a Vertex AI host: a native
     * Gemini call can move only to another of Vertex AI's Gemini models.
     */
    public static ModelOption cheapestVertexAiModel(Provider provider, String model) {
        if (provider == Provider.GEMINI) {
            return cheapestIn(VERTEX_GEMINI_PRICING);
        }
        return cheapestModel(provider, model);
    }

    private static ModelOption cheapestIn(List<Map.Entry<String, PricingEntry>> table) {
        if (table == null || table.isEmpty()) {
            return null;
        }
        Map.Entry<String, PricingEntry> cheapest = null;
        double cheapestBlended = Double.MAX_VALUE;
        for (Map.Entry<String, PricingEntry> e : table) {
            double blended = e.getValue().getInputPerMillion() + e.getValue().getOutputPerMillion();
            if (blended < cheapestBlended) {
                cheapestBlended = blended;
                cheapest = e;
            }
        }
        return cheapest == null ? null : new ModelOption(cheapest.getKey(), cheapestBlended);
    }

    /**
     * The blended (input+output per-million) rate for a provider/model, or
     * {@code null} when the model is unpriced.
     */
    public static Double blendedPerMillion(Provider provider, String model) {
        return blended(getPricing(provider, model));
    }

    /**
     * {@link #blendedPerMillion(Provider, String)} for a call sent to a Vertex AI host, priced by
     * {@link #getVertexAiPricing(Provider, String)}.
     */
    public static Double vertexAiBlendedPerMillion(Provider provider, String model) {
        return blended(getVertexAiPricing(provider, model));
    }

    private static Double blended(PricingEntry pricing) {
        if (pricing == null) {
            return null;
        }
        return pricing.getInputPerMillion() + pricing.getOutputPerMillion();
    }
}
