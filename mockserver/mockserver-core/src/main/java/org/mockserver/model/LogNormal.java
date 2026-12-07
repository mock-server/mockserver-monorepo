package org.mockserver.model;

import java.util.Objects;

/**
 * A log-normal distribution: a sample is {@code median * exp(sigma * z)} for a standard
 * normal {@code z}, rounded and at least {@code min}. {@code sigma} is the multiplicative
 * spread: 0 always gives the median, and 0.7 puts about two thirds of samples between
 * half and double the median.
 */
public class LogNormal extends ObjectWithJsonToString {
    /** Matches the JSON schema's maximum for {@code outputTokens}. */
    public static final double MAX_VALUE = 100_000;

    private int hashCode;
    private Double median;
    private Double sigma;
    private Double min;

    public static LogNormal logNormal() {
        return new LogNormal();
    }

    public LogNormal withMedian(Double median) {
        if (median != null && !(median > 0 && median <= MAX_VALUE)) {
            throw new IllegalArgumentException("median must be > 0 and <= " + (long) MAX_VALUE);
        }
        this.median = median;
        this.hashCode = 0;
        return this;
    }

    public Double getMedian() {
        return median;
    }

    public LogNormal withSigma(Double sigma) {
        if (sigma != null && !(sigma >= 0 && Double.isFinite(sigma))) {
            throw new IllegalArgumentException("sigma must be a finite number >= 0");
        }
        this.sigma = sigma;
        this.hashCode = 0;
        return this;
    }

    public Double getSigma() {
        return sigma;
    }

    /** Lowest value a sample can take; when unset, the generator uses 1. */
    public LogNormal withMin(Double min) {
        if (min != null && !(min >= 0 && min <= MAX_VALUE)) {
            throw new IllegalArgumentException("min must be >= 0 and <= " + (long) MAX_VALUE);
        }
        this.min = min;
        this.hashCode = 0;
        return this;
    }

    public Double getMin() {
        return min;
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
        LogNormal that = (LogNormal) o;
        return Objects.equals(median, that.median) &&
            Objects.equals(sigma, that.sigma) &&
            Objects.equals(min, that.min);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(median, sigma, min);
        }
        return hashCode;
    }
}
