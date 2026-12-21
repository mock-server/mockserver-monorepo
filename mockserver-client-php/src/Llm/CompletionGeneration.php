<?php

declare(strict_types=1);

namespace MockServer\Llm;

use InvalidArgumentException;

/**
 * Generates each completion from distributions instead of a fixed text, wired as
 * {@code completion.generate} (mirrors org.mockserver.model.CompletionGeneration).
 *
 * The server samples the output length, streaming rate and time-to-first-token per
 * request and computes {@code usage} from the generated text. A {@code seed} is
 * combined with a per-request seed, so a run is reproducible while distinct
 * requests still vary.
 */
class CompletionGeneration implements \JsonSerializable
{
    /** Matches the server schema's maximum. */
    private const MAX_TOKENS_PER_SECOND = 10000;

    private ?LogNormal $outputTokens = null;
    private ?LogNormal $tokensPerSecond = null;
    private ?Ttft $ttft = null;
    private ?int $seed = null;

    /**
     * Static factory mirroring {@code Llm.generation()}.
     */
    public static function generation(): self
    {
        return new self();
    }

    public function withOutputTokens(LogNormal $outputTokens): self
    {
        $this->outputTokens = $outputTokens;
        return $this;
    }

    public function withTokensPerSecond(LogNormal $tokensPerSecond): self
    {
        foreach ([$tokensPerSecond->getMedian(), $tokensPerSecond->getMin()] as $value) {
            if ($value !== null && $value > self::MAX_TOKENS_PER_SECOND) {
                throw new InvalidArgumentException(
                    'tokensPerSecond median and min must be <= ' . self::MAX_TOKENS_PER_SECOND
                );
            }
        }
        $this->tokensPerSecond = $tokensPerSecond;
        return $this;
    }

    public function withTtft(Ttft $ttft): self
    {
        $this->ttft = $ttft;
        return $this;
    }

    public function withSeed(int $seed): self
    {
        $this->seed = $seed;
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
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        $data = [];
        if ($this->outputTokens !== null) {
            $data['outputTokens'] = $this->outputTokens->toArray() ?: new \stdClass();
        }
        if ($this->tokensPerSecond !== null) {
            $data['tokensPerSecond'] = $this->tokensPerSecond->toArray() ?: new \stdClass();
        }
        if ($this->ttft !== null) {
            $data['ttft'] = $this->ttft->toArray() ?: new \stdClass();
        }
        if ($this->seed !== null) {
            $data['seed'] = $this->seed;
        }
        return $data;
    }
}
