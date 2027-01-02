<?php

declare(strict_types=1);

namespace MockServer\Exception;

/**
 * Thrown when the server rejects a request as invalid (HTTP 400) or names something that does not exist (HTTP 404).
 */
class InvalidRequestException extends ServerErrorException
{
}
