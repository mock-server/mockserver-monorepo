<?php

declare(strict_types=1);

namespace MockServer\Exception;

/**
 * Thrown when a verification call fails (HTTP 406 from MockServer).
 */
class VerificationException extends MockServerException
{
    public function __construct(
        string $message = '',
        int $code = 0,
        ?\Throwable $previous = null,
        private readonly string $body = '',
    ) {
        parent::__construct($message, $code, $previous);
    }

    /**
     * MockServer's answer as it sent it, cut at {@see ServerErrorException::MAX_ERROR_BODY} bytes; empty when the
     * exception was not made from an answer.
     */
    public function getBody(): string
    {
        return $this->body;
    }
}
