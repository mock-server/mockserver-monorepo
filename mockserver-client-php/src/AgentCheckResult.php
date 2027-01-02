<?php

declare(strict_types=1);

namespace MockServer;

/**
 * The answer to an agent-run check: {@see $status} is MockServer's HTTP status, {@see $passed} is true only for a
 * 202, and {@see $body} is its JSON decoded to arrays and kept whole, fields this client does not know included.
 *
 * {@see $result} (PASS, FAIL, INCONCLUSIVE, or another a newer server sends), {@see $summary}, {@see $text} and
 * {@see $problems} are read from the body: null (an empty list for the problems) when it does not have them.
 */
final class AgentCheckResult
{
    public readonly bool $passed;

    public readonly ?string $result;

    public readonly ?string $summary;

    /** The verdict worded for a failure message: "<RESULT>: <summary>", then a line per problem with its fix. */
    public readonly ?string $text;

    /**
     * Each problem as sent (kind, location, expected, found, message, hint, ...); kind may be one this client does
     * not know.
     *
     * @var list<array<string, mixed>>
     */
    public readonly array $problems;

    public function __construct(
        public readonly int $status,
        public readonly mixed $body,
    ) {
        $this->passed = $status === 202;
        $fields = is_array($body) ? $body : [];
        $this->result = self::stringField($fields, 'result');
        $this->summary = self::stringField($fields, 'summary');
        $this->text = self::stringField($fields, 'text');
        $problems = [];
        if (isset($fields['problems']) && is_array($fields['problems'])) {
            foreach ($fields['problems'] as $problem) {
                if (is_array($problem)) {
                    $problems[] = $problem;
                }
            }
        }
        $this->problems = $problems;
    }

    /** @param array<mixed> $fields */
    private static function stringField(array $fields, string $name): ?string
    {
        return isset($fields[$name]) && is_string($fields[$name]) ? $fields[$name] : null;
    }
}
