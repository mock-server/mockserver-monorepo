package org.mockserver.model;

import java.util.Objects;

/**
 * Generates a completion for each request instead of serving a fixed {@code text}: the
 * output length is sampled from a log-normal, the text is filler of exactly that many
 * tokens, time-to-first-token grows with the prompt size, and {@code usage} is computed
 * from the generated text. With a non-blank {@code outputSchema} the generated text is a
 * schema-valid JSON document; the server rejects a schema with no string field that can
 * carry generated text. All fields are optional; {@code sigma: 0} gives a fixed length.
 */
public class CompletionGeneration extends ObjectWithJsonToString {
    private int hashCode;
    private LogNormal outputTokens;
    private LogNormal tokensPerSecond;
    private Ttft ttft;
    private Long seed;

    public static CompletionGeneration generation() {
        return new CompletionGeneration();
    }

    public CompletionGeneration withOutputTokens(LogNormal outputTokens) {
        this.outputTokens = outputTokens;
        this.hashCode = 0;
        return this;
    }

    public LogNormal getOutputTokens() {
        return outputTokens;
    }

    /** Matches the JSON schema's maximum. */
    private static final double MAX_TOKENS_PER_SECOND = 10_000;

    public CompletionGeneration withTokensPerSecond(LogNormal tokensPerSecond) {
        if (tokensPerSecond != null
            && ((tokensPerSecond.getMedian() != null && tokensPerSecond.getMedian() > MAX_TOKENS_PER_SECOND)
            || (tokensPerSecond.getMin() != null && tokensPerSecond.getMin() > MAX_TOKENS_PER_SECOND))) {
            throw new IllegalArgumentException("tokensPerSecond median and min must be <= " + (long) MAX_TOKENS_PER_SECOND);
        }
        this.tokensPerSecond = tokensPerSecond;
        this.hashCode = 0;
        return this;
    }

    public LogNormal getTokensPerSecond() {
        return tokensPerSecond;
    }

    public CompletionGeneration withTtft(Ttft ttft) {
        this.ttft = ttft;
        this.hashCode = 0;
        return this;
    }

    public Ttft getTtft() {
        return ttft;
    }

    /**
     * Seed for a reproducible run, combined with a seed derived from each request's method,
     * path and body: the same seed and request give the same output, different requests vary.
     */
    public CompletionGeneration withSeed(Long seed) {
        this.seed = seed;
        this.hashCode = 0;
        return this;
    }

    public Long getSeed() {
        return seed;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        if (hashCode() != o.hashCode()) {
            return false;
        }
        CompletionGeneration that = (CompletionGeneration) o;
        return Objects.equals(outputTokens, that.outputTokens) &&
            Objects.equals(tokensPerSecond, that.tokensPerSecond) &&
            Objects.equals(ttft, that.ttft) &&
            Objects.equals(seed, that.seed);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(outputTokens, tokensPerSecond, ttft, seed);
        }
        return hashCode;
    }
}
