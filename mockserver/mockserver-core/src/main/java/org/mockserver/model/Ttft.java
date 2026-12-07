package org.mockserver.model;

import java.util.Objects;

/**
 * Time-to-first-token for a generated completion:
 * {@code baseMs + msPerKiloInputTokens * inputTokens / 1000}, with an optional relative
 * {@code jitter} (as in {@link StreamingPhysics#getJitter()}). The per-kilo term models
 * prefill, so TTFT grows as a conversation's history grows.
 */
public class Ttft extends ObjectWithJsonToString {
    /** Matches the JSON schema's maximum. */
    private static final double MAX_MS = 1_000_000;

    private int hashCode;
    private Double baseMs;
    private Double msPerKiloInputTokens;
    private Double jitter;

    public static Ttft ttft() {
        return new Ttft();
    }

    public Ttft withBaseMs(Double baseMs) {
        if (baseMs != null && !(baseMs >= 0 && baseMs <= MAX_MS)) {
            throw new IllegalArgumentException("baseMs must be >= 0 and <= " + (long) MAX_MS);
        }
        this.baseMs = baseMs;
        this.hashCode = 0;
        return this;
    }

    public Double getBaseMs() {
        return baseMs;
    }

    public Ttft withMsPerKiloInputTokens(Double msPerKiloInputTokens) {
        if (msPerKiloInputTokens != null && !(msPerKiloInputTokens >= 0 && msPerKiloInputTokens <= MAX_MS)) {
            throw new IllegalArgumentException("msPerKiloInputTokens must be >= 0 and <= " + (long) MAX_MS);
        }
        this.msPerKiloInputTokens = msPerKiloInputTokens;
        this.hashCode = 0;
        return this;
    }

    public Double getMsPerKiloInputTokens() {
        return msPerKiloInputTokens;
    }

    public Ttft withJitter(Double jitter) {
        if (jitter != null && !(jitter >= 0.0 && jitter <= 1.0)) {
            throw new IllegalArgumentException("jitter must be between 0.0 and 1.0");
        }
        this.jitter = jitter;
        this.hashCode = 0;
        return this;
    }

    public Double getJitter() {
        return jitter;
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
        Ttft that = (Ttft) o;
        return Objects.equals(baseMs, that.baseMs) &&
            Objects.equals(msPerKiloInputTokens, that.msPerKiloInputTokens) &&
            Objects.equals(jitter, that.jitter);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(baseMs, msPerKiloInputTokens, jitter);
        }
        return hashCode;
    }
}
