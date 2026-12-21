<?php

declare(strict_types=1);

namespace MockServer\Llm;

use InvalidArgumentException;

/**
 * A log-normal distribution in {@code completion.generate}
 * (mirrors org.mockserver.model.LogNormal).
 *
 * A sample is {@code median * exp(sigma * z)}, rounded and at least {@code min};
 * a {@code sigma} of 0 always gives the median.
 */
class LogNormal implements \JsonSerializable
{
    /** Matches the server schema's maximum for {@code outputTokens}. */
    public const MAX_VALUE = 100000;

    private int|float|null $median = null;
    private int|float|null $sigma = null;
    private int|float|null $min = null;

    /**
     * Static factory mirroring {@code Llm.logNormal()}.
     */
    public static function logNormal(): self
    {
        return new self();
    }

    public function withMedian(int|float $median): self
    {
        if (!($median > 0 && $median <= self::MAX_VALUE)) {
            throw new InvalidArgumentException('median must be > 0 and <= ' . self::MAX_VALUE);
        }
        $this->median = $median;
        return $this;
    }

    public function withSigma(int|float $sigma): self
    {
        if (!($sigma >= 0 && is_finite((float) $sigma))) {
            throw new InvalidArgumentException('sigma must be a finite number >= 0');
        }
        $this->sigma = $sigma;
        return $this;
    }

    /**
     * Lowest value a sample can take; the server uses 1 when unset.
     */
    public function withMin(int|float $min): self
    {
        if (!($min >= 0 && $min <= self::MAX_VALUE)) {
            throw new InvalidArgumentException('min must be >= 0 and <= ' . self::MAX_VALUE);
        }
        $this->min = $min;
        return $this;
    }

    public function getMedian(): int|float|null
    {
        return $this->median;
    }

    public function getMin(): int|float|null
    {
        return $this->min;
    }

    /**
     * @return array<string, mixed>
     */
    public function jsonSerialize(): array
    {
        return $this->toArray();
    }

    /**
     * @return array<string, int|float>
     */
    public function toArray(): array
    {
        $data = [];
        if ($this->median !== null) {
            $data['median'] = $this->median;
        }
        if ($this->sigma !== null) {
            $data['sigma'] = $this->sigma;
        }
        if ($this->min !== null) {
            $data['min'] = $this->min;
        }
        return $data;
    }
}
