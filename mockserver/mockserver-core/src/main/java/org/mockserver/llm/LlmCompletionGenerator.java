package org.mockserver.llm;

import org.mockserver.model.Completion;
import org.mockserver.model.CompletionGeneration;
import org.mockserver.model.Delay;
import org.mockserver.model.LogNormal;
import org.mockserver.model.StreamingPhysics;
import org.mockserver.model.Ttft;
import org.mockserver.model.Usage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Generates a per-request {@link Completion} from a {@link CompletionGeneration}, so a
 * mock behaves like a model with variable output instead of returning a fixed fixture.
 *
 * <p>The result is self-consistent: the text is filler of exactly the sampled token
 * count, so {@code usage.outputTokens} matches it; with an {@code outputSchema} it is
 * instead a schema-valid JSON document of about that size (see
 * {@link StructuredOutputTemplate}). {@code usage.inputTokens} is the request's prompt
 * estimate, and time-to-first-token grows with it. Sampling is seeded (see
 * {@link #resolveSeed}), so the same seed gives the same output.
 */
public final class LlmCompletionGenerator {

    // Every word is 1-5 lowercase letters, which TokenCounter scores as exactly one
    // token, so N words joined by spaces measure exactly N tokens.
    private static final String[] WORDS = initWords();

    private static String[] initWords() {
        String raw = "the of and to in is that for it as with was on be at by this had not are but "
            + "from or have an they which one you were all we her she there would their will when who "
            + "him been has more if no out do so can what up said than its now find long down day did "
            + "get come made may part over new even want any right take mean well back much before "
            + "move same too also form just help put small large great still such both other many "
            + "these those then them only into first last next each about after above below under "
            + "again once here where why how some your mine ours water heat wood food glass paper "
            + "metal stone grass light sound house road door hand head foot plant tree seed leaf "
            + "root stem skin bone cell wave force power speed scale range level point line area "
            + "place case group study model stage step unit layer field";
        List<String> kept = new ArrayList<>();
        for (String word : raw.split("\\s+")) {
            if (word.matches("[a-z]{1,5}")) {
                kept.add(word);
            }
        }
        return kept.toArray(new String[0]);
    }

    private static final int MAX_OUTPUT_TOKENS = 100_000;
    private static final int FILLER_CACHE_MAX_LENGTHS = 128;
    // longer filler is built per request: caching several ~100 KB+ strings per length costs too much memory
    private static final int FILLER_CACHE_MAX_TOKENS = 8192;
    private static final int FILLER_CANDIDATES_PER_LENGTH = 4;
    // lock-free reads; once full, new lengths are built per request rather than cached
    private static final Map<Integer, List<String>> FILLER_CACHE = new ConcurrentHashMap<>();

    private LlmCompletionGenerator() {
        // utility class
    }

    /**
     * Generate the completion for one request. The result carries generated text, usage
     * computed from that text and {@code inputTokens}, and sampled streaming physics.
     *
     * @param completion  the expectation's completion; never mutated
     * @param generation  its {@code generate} config
     * @param inputTokens the request's prompt-token estimate
     * @param seed        the per-request seed, from {@link #resolveSeed}
     * @param streaming   whether the response will stream
     */
    public static Completion generate(Completion completion,
                                      CompletionGeneration generation,
                                      int inputTokens,
                                      long seed,
                                      boolean streaming) {
        Random random = new Random(seed);

        Integer outputTokens = sampleOutputTokens(generation.getOutputTokens(), random);
        Integer tokensPerSecond = sampleTokensPerSecond(generation.getTokensPerSecond(), random);

        String text = null;
        int textTokens = outputTokens;
        StructuredOutputTemplate template = StructuredOutputTemplate.forSchema(completion.getOutputSchema());
        if (template != null) {
            try {
                text = template.render(outputTokens, random);
                textTokens = TokenCounter.estimateTokens(text);
            } catch (Exception e) {
                // text stays null: fall back to plain filler; outputSchema validation reports the mismatch
            }
        }
        if (text == null) {
            text = fillerText(outputTokens, random);
        }

        // without generate, the copy can never be generated again or serialised with it
        Completion generated = completion.mutableCopy()
            .withGenerate(null)
            .withText(text)
            .withUsage(usageFor(completion, inputTokens, textTokens));

        StreamingPhysics sampled = sampledPhysics(generation, tokensPerSecond, inputTokens, random,
            snapshotOf(completion.getStreamingPhysics()));
        if (sampled != null) {
            // snapshotOf copied the declared physics, so this never touches the expectation's object
            generated.withStreamingPhysics(sampled);
        }
        if (streaming && generated.getStreaming() == null) {
            generated.withStreaming(Boolean.TRUE);
        }
        if (!streaming) {
            generated.withStreaming(Boolean.FALSE);
        }
        return generated;
    }

    /**
     * The seed for one request: {@code requestSeed}, mixed with {@code generation.seed} when
     * one is declared. A declared seed makes a run reproducible; different requests still vary.
     */
    public static long resolveSeed(CompletionGeneration generation, long requestSeed) {
        if (generation.getSeed() == null) {
            return requestSeed;
        }
        // the golden-ratio multiply spreads nearby seeds (1, 2, 3...) far apart
        return Long.rotateLeft(generation.getSeed() * 0x9E3779B97F4A7C15L, 31) ^ requestSeed;
    }

    /**
     * Whether {@code generate} can produce text that conforms to {@code outputSchema}: true
     * for a blank schema, or when a schema-valid JSON document has a string field that
     * accepts free text, which generation pads to the sampled length.
     */
    public static boolean supportsOutputSchema(String outputSchema) {
        return outputSchema == null || outputSchema.trim().isEmpty()
            || StructuredOutputTemplate.forSchema(outputSchema) != null;
    }

    /** Sample the output length, between 1 and {@link #MAX_OUTPUT_TOKENS}; 1 without a distribution. */
    static int sampleOutputTokens(LogNormal outputTokens, Random random) {
        int sampled = sampleInt(outputTokens, random, 1);
        return Math.min(Math.max(sampled, 1), MAX_OUTPUT_TOKENS);
    }

    /** Sample the streaming rate, between 1 and 10000; null without a distribution. */
    static Integer sampleTokensPerSecond(LogNormal tokensPerSecond, Random random) {
        if (tokensPerSecond == null || tokensPerSecond.getMedian() == null) {
            return null;
        }
        int sampled = sampleInt(tokensPerSecond, random, 1);
        if (sampled < 1) {
            sampled = 1;
        }
        return Math.min(sampled, 10000);
    }

    /**
     * The declared physics with the sampled rate and a time-to-first-token of
     * {@code baseMs + msPerKiloInputTokens * inputTokens / 1000} (plus jitter) laid over it.
     * Other declared fields are kept. Returns null when neither rate nor TTFT is declared.
     */
    static StreamingPhysics sampledPhysics(CompletionGeneration generation,
                                          Integer tokensPerSecond,
                                          int inputTokens,
                                          Random random,
                                          StreamingPhysics declared) {
        Ttft ttft = generation.getTtft();
        if (tokensPerSecond == null && ttft == null) {
            return null;
        }
        StreamingPhysics physics = declared != null ? declared : StreamingPhysics.streamingPhysics();
        if (tokensPerSecond != null) {
            physics.withTokensPerSecond(tokensPerSecond);
        }
        if (ttft != null) {
            double base = ttft.getBaseMs() != null ? ttft.getBaseMs() : 0.0;
            double perKilo = ttft.getMsPerKiloInputTokens() != null ? ttft.getMsPerKiloInputTokens() : 0.0;
            double ttftMs = base + perKilo * (inputTokens / 1000.0);
            double jitter = ttft.getJitter() != null ? ttft.getJitter() : 0.0;
            if (jitter > 0.0) {
                ttftMs *= 1.0 + (random.nextDouble() * 2 * jitter - jitter);
            }
            physics.withTimeToFirstToken(new Delay(TimeUnit.MILLISECONDS, Math.max(0, Math.round(ttftMs))));
        }
        return physics;
    }

    /** Declared usage with the input and output counts replaced; cached and reasoning counts are kept. */
    private static Usage usageFor(Completion completion, int inputTokens, int outputTokens) {
        Usage existing = completion.getUsage();
        Usage usage = existing != null ? copyUsage(existing) : Usage.usage();
        usage.withInputTokens(Math.max(0, inputTokens));
        usage.withOutputTokens(outputTokens);
        return usage;
    }

    static int cacheSizeForTesting() {
        return FILLER_CACHE.size();
    }

    /** Filler text of exactly {@code tokenCount} tokens, picked from cached candidates when possible. */
    static String fillerText(int tokenCount, Random random) {
        if (tokenCount <= 0) {
            return "";
        }
        if (tokenCount > FILLER_CACHE_MAX_TOKENS) {
            return buildFiller(tokenCount, random);
        }
        List<String> candidates = FILLER_CACHE.get(tokenCount);
        if (candidates == null) {
            if (FILLER_CACHE.size() >= FILLER_CACHE_MAX_LENGTHS) {
                return buildFiller(tokenCount, random);
            }
            candidates = FILLER_CACHE.computeIfAbsent(tokenCount, LlmCompletionGenerator::fillerCandidates);
        }
        return candidates.get(random.nextInt(candidates.size()));
    }

    private static List<String> fillerCandidates(int tokenCount) {
        List<String> candidates = new ArrayList<>(FILLER_CANDIDATES_PER_LENGTH);
        for (int i = 0; i < FILLER_CANDIDATES_PER_LENGTH; i++) {
            // a different seed per candidate, so the candidates differ
            candidates.add(buildFiller(tokenCount, new Random(tokenCount * 31L + i)));
        }
        return candidates;
    }

    /** {@code targetTokens} random words from {@link #WORDS}, joined by single spaces. */
    private static String buildFiller(int targetTokens, Random random) {
        StringBuilder sb = new StringBuilder(targetTokens * 6);
        for (int i = 0; i < targetTokens; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(WORDS[random.nextInt(WORDS.length)]);
        }
        return sb.toString();
    }

    /** A rounded sample from {@code spec}, at least its {@code min} (default 1). */
    private static int sampleInt(LogNormal spec, Random random, int defaultMin) {
        if (spec == null || spec.getMedian() == null) {
            return defaultMin;
        }
        double sigma = spec.getSigma() != null ? spec.getSigma() : 0.0;
        // capped so the int cast below cannot overflow, even if builder validation was bypassed
        double min = Math.min(spec.getMin() != null ? spec.getMin() : 1.0, MAX_OUTPUT_TOKENS);
        double sample = spec.getMedian() * Math.exp(sigma * random.nextGaussian());
        if (sample < min) {
            return (int) Math.round(min);
        }
        if (sample > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.round(sample);
    }

    /**
     * A copy of the declared physics, or null. {@link StreamingPhysics} setters mutate
     * in place, so sampled values must go on a copy, never on the expectation's object.
     */
    static StreamingPhysics snapshotOf(StreamingPhysics declared) {
        if (declared == null) {
            return null;
        }
        return StreamingPhysics.streamingPhysics()
            .withTimeToFirstToken(declared.getTimeToFirstToken())
            .withTokensPerSecond(declared.getTokensPerSecond())
            .withJitter(declared.getJitter())
            .withSeed(declared.getSeed())
            .withSubwordStreaming(declared.getSubwordStreaming());
    }

    private static Usage copyUsage(Usage source) {
        return Usage.usage()
            .withInputTokens(source.getInputTokens())
            .withOutputTokens(source.getOutputTokens())
            .withCachedInputTokens(source.getCachedInputTokens())
            .withCacheCreationTokens(source.getCacheCreationTokens())
            .withReasoningTokens(source.getReasoningTokens());
    }
}
