<?php

declare(strict_types=1);

namespace MockServer\Llm;

use InvalidArgumentException;

/**
 * Time-to-first-token for a generated completion (mirrors org.mockserver.model.Ttft):
 * {@code baseMs + msPerKiloInputTokens * inputTokens / 1000}, with an optional
 * relative {@code jitter}, so it grows with the request's prompt size.
 */
class Ttft implements \JsonSerializable
{
    /** Matches the server schema's maximum. */
    private const MAX_MS = 1000000;

    private int|float|null $baseMs = null;
    private int|float|null $msPerKiloInputTokens = null;
    private int|float|null $jitter = null;

    /**
     * Static factory mirroring {@code Llm.ttft()}.
     */
    public static function ttft(): self
    {
        return new self();
    }

    public function withBaseMs(int|float $baseMs): self
    {
        if (!($baseMs >= 0 && $baseMs <= self::MAX_MS)) {
            throw new InvalidArgumentException('baseMs must be >= 0 and <= ' . self::MAX_MS);
        }
        $this->baseMs = $baseMs;
        return $this;
    }

    public function withMsPerKiloInputTokens(int|float $msPerKiloInputTokens): self
    {
        if (!($msPerKiloInputTokens >= 0 && $msPerKiloInputTokens <= self::MAX_MS)) {
            throw new InvalidArgumentException('msPerKiloInputTokens must be >= 0 and <= ' . self::MAX_MS);
        }
        $this->msPerKiloInputTokens = $msPerKiloInputTokens;
        return $this;
    }

    public function withJitter(int|float $jitter): self
    {
        if (!($jitter >= 0.0 && $jitter <= 1.0)) {
            throw new InvalidArgumentException('jitter must be between 0.0 and 1.0');
        }
        $this->jitter = $jitter;
        return $this;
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
        if ($this->baseMs !== null) {
            $data['baseMs'] = $this->baseMs;
        }
        if ($this->msPerKiloInputTokens !== null) {
            $data['msPerKiloInputTokens'] = $this->msPerKiloInputTokens;
        }
        if ($this->jitter !== null) {
            $data['jitter'] = $this->jitter;
        }
        return $data;
    }
}
