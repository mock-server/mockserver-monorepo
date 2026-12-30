<?php

declare(strict_types=1);

namespace MockServer\Diagnostics;

/**
 * One reason a value failed a JSON or XML schema check, or could not be
 * checked. The server always sends a kind and a message; a kind or schema
 * type a newer server added is kept as sent.
 */
final class SchemaProblem
{
    /**
     * @param string|null $kind What failed, such as TYPE, REQUIRED or PATTERN.
     * @param string|null $schemaType JSON_SCHEMA or XML_SCHEMA.
     * @param string|null $keyword The schema keyword that failed, such as type or required.
     * @param string|null $location Where in the value, such as $.address.zip, or the header, query parameter
     *        or cookie name it is under; null for the whole value.
     * @param string|null $pointer The same place as a JSON pointer, such as /address/zip.
     * @param string|null $expected What the schema expects there.
     * @param string|null $found What the value holds there, quoted.
     * @param string|null $branch Which alternative of a oneOf or anyOf, such as "alternative 2 of 3".
     * @param string|null $message What is wrong, without the location.
     * @param string|null $hint What to change.
     */
    public function __construct(
        public readonly ?string $kind,
        public readonly ?string $schemaType,
        public readonly ?string $keyword,
        public readonly ?string $location,
        public readonly ?string $pointer,
        public readonly ?string $expected,
        public readonly ?string $found,
        public readonly ?string $branch,
        public readonly ?string $message,
        public readonly ?string $hint,
    ) {
    }

    /** @param array<string, mixed> $data */
    public static function fromArray(array $data): self
    {
        return new self(
            Fields::string($data, 'kind'),
            Fields::string($data, 'schemaType'),
            Fields::string($data, 'keyword'),
            Fields::string($data, 'location'),
            Fields::string($data, 'pointer'),
            Fields::string($data, 'expected'),
            Fields::string($data, 'found'),
            Fields::string($data, 'branch'),
            Fields::string($data, 'message'),
            Fields::string($data, 'hint'),
        );
    }
}
