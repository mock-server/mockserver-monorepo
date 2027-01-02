<?php

declare(strict_types=1);

namespace MockServer\Exception;

/**
 * An error answer from MockServer: the request reached it and was refused, or failed inside it.
 *
 * The message is the server's own text, unchanged. With a body that is not MockServer's error JSON (an older server,
 * or a proxy in between) the message is the body as sent, or an older server's JSON "message" or "error". Match on
 * {@see getKind()} and {@see getStatus()}, not on the wording, which may improve.
 *
 * A 400 or 404 is the subclass {@see InvalidRequestException}, and a 403 from a feature that is switched off
 * {@see FeatureNotEnabledException}, so code that caught those still does. A local argument check throws
 * \InvalidArgumentException, a failed verification a {@see VerificationException}, and a failure to reach MockServer a
 * {@see ConnectionException}.
 */
class ServerErrorException extends MockServerException
{
    /** The most bytes of a message or body an error keeps; a longer one is cut and marked. */
    public const MAX_ERROR_BODY = 1048576;

    private const TRUNCATED = "\n[truncated by the client]";

    /**
     * @param list<array<string, mixed>> $problems
     */
    public function __construct(
        string $message = '',
        private readonly int $status = 0,
        private readonly ?string $kind = null,
        private readonly array $problems = [],
        private readonly ?string $fix = null,
        private readonly string $body = '',
    ) {
        parent::__construct($message, $status);
    }

    /**
     * The error for an answer with this status and body.
     */
    public static function fromResponse(int $status, string $body): static
    {
        $json = null;
        if (str_starts_with(ltrim($body), '{')) {
            try {
                $decoded = json_decode($body, true, 512, JSON_THROW_ON_ERROR);
                $json = is_array($decoded) && !array_is_list($decoded) ? $decoded : null;
            } catch (\JsonException) {
                $json = null;
            }
        }
        $text = null;
        foreach (['text', 'message', 'error'] as $field) {
            if ($json !== null && isset($json[$field]) && is_string($json[$field])) {
                $text = $json[$field];
                break;
            }
        }
        $problems = [];
        if ($json !== null && isset($json['problems']) && is_array($json['problems'])) {
            foreach ($json['problems'] as $problem) {
                if (is_array($problem)) {
                    $problems[] = $problem;
                }
            }
        }
        // the statuses this client has always raised as an InvalidRequestException
        $class = static::class === self::class && in_array($status, [400, 404], true)
            ? InvalidRequestException::class
            : static::class;
        return new $class(
            self::capped($text ?? ($body !== '' ? $body : "HTTP {$status}")),
            $status,
            $json !== null && isset($json['kind']) && is_string($json['kind']) ? $json['kind'] : null,
            $problems,
            $json !== null && isset($json['fix']) && is_string($json['fix']) ? $json['fix'] : null,
            self::capped($body),
        );
    }

    private static function capped(string $value): string
    {
        if (strlen($value) <= self::MAX_ERROR_BODY) {
            return $value;
        }
        $cut = self::MAX_ERROR_BODY;
        while ($cut > 0 && (ord($value[$cut]) & 0xC0) === 0x80) {
            $cut--;
        }
        return substr($value, 0, $cut) . self::TRUNCATED;
    }

    /** The HTTP status code of the answer. */
    public function getStatus(): int
    {
        return $this->status;
    }

    /**
     * The error's kind, such as INVALID_EXPECTATION, or null when the body is not MockServer's error JSON. A newer
     * server may send a kind this client does not know, so treat an unknown kind by its status.
     */
    public function getKind(): ?string
    {
        return $this->kind;
    }

    /**
     * Each problem the server listed, in its order, as decoded from the JSON (kind, location, pointer, message,
     * hint, expected, found); empty when it listed none.
     *
     * @return list<array<string, mixed>>
     */
    public function getProblems(): array
    {
        return $this->problems;
    }

    /** What to do about the error, in the server's words, or null. */
    public function getFix(): ?string
    {
        return $this->fix;
    }

    /** The response body exactly as the server sent it, cut at {@see MAX_ERROR_BODY} bytes. */
    public function getBody(): string
    {
        return $this->body;
    }
}
