<?php

declare(strict_types=1);

namespace MockServer\Tests\Unit;

use GuzzleHttp\Client as GuzzleClient;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Middleware;
use GuzzleHttp\Psr7\Response;
use MockServer\Expectation;
use MockServer\HttpRequest;
use MockServer\LoadCheck;
use MockServer\MockServerClient;
use PHPUnit\Framework\TestCase;

/**
 * A key a model does not know is kept by fromArray() and sent back, as written, by toArray(), so the
 * server (not the client) can refuse a mistyped field and name it with a "did you mean" hint.
 */
final class UnknownFieldsTest extends TestCase
{
    private const JSON_FLAGS = JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES;

    public function testTopLevelRequestTypoIsSentAsWritten(): void
    {
        $this->assertSame(['paht' => '/x'], HttpRequest::fromArray(['paht' => '/x'])->toArray());
    }

    public function testKnownFieldBesideTheTypoIsSentAsBefore(): void
    {
        $request = HttpRequest::fromArray(['method' => 'GET', 'paht' => '/x']);

        $this->assertSame('GET', $request->getMethod());
        $this->assertNull($request->getPath());
        $this->assertSame(['method' => 'GET', 'paht' => '/x'], $request->toArray());
    }

    public function testTyposAtEveryLevelOfAnExpectationReachTheWire(): void
    {
        $data = [
            'httpRequest' => ['paht' => '/x', 'method' => 'GET'],
            'httpResponse' => ['statusCode' => 201, 'bdoy' => 'hello'],
            'times' => ['remainingTimes' => 2, 'unlimted' => false],
            'tiems' => 1,
        ];

        $wire = json_decode(json_encode(Expectation::fromArray($data), self::JSON_FLAGS), true, 512, JSON_THROW_ON_ERROR);

        $this->assertSame($data, $wire);
        $this->assertSame('GET', Expectation::fromArray($data)->getHttpRequest()->getMethod());
    }

    public function testUnknownKeyAppearsOnceOnTheWire(): void
    {
        $json = json_encode(Expectation::fromArray(['httpRequest' => ['paht' => '/x']]), self::JSON_FLAGS);

        $this->assertSame(1, substr_count($json, '"paht"'));
    }

    public function testKeptKeyNeverReplacesAKeyTheModelWrites(): void
    {
        // method written as {not, value} does not fit the typed field, so it is kept as read;
        // setting the method afterwards wins.
        $request = HttpRequest::fromArray(['method' => ['not' => true, 'value' => 'GET'], 'paht' => '/x']);
        $request->method('POST');

        $this->assertSame(['method' => 'POST', 'paht' => '/x'], $request->toArray());
    }

    public function testLoadCheckTypoIsSentAsWritten(): void
    {
        $check = LoadCheck::fromArray(['source' => 'STATUS', 'comparator' => 'EQUALS', 'value' => '200', 'vlaue' => '201']);

        $this->assertSame('200', $check->getValue());
        $this->assertSame(
            ['source' => 'STATUS', 'comparator' => 'EQUALS', 'value' => '200', 'vlaue' => '201'],
            $check->toArray(),
        );
    }

    public function testLoadCheckKeptKeyNeverReplacesAModelledKey(): void
    {
        $check = LoadCheck::fromArray(['source' => 'STATUS', 'comparator' => 'EQUALS', 'value' => 200, 'x' => 1]);

        $this->assertSame(['source' => 'STATUS', 'comparator' => 'EQUALS', 'value' => '200', 'x' => 1], $check->toArray());
    }

    public function testFieldTheClientDoesNotKnowIsSentBackOnReUpsert(): void
    {
        $history = [];
        $retrieved = [[
            'id' => 'one',
            'httpRequest' => ['path' => '/x', 'newMatcher' => ['k' => 1]],
            'httpResponse' => ['statusCode' => 200],
            'futureAction' => true,
        ]];
        $client = $this->clientAnswering([
            new Response(200, [], json_encode($retrieved, self::JSON_FLAGS)),
            new Response(201, [], '[]'),
        ], $history);

        foreach ($client->retrieveActiveExpectationsForResend() as $expectation) {
            $client->upsertExpectation($expectation);
        }

        $sent = json_decode((string) $history[1]['request']->getBody(), true, 512, JSON_THROW_ON_ERROR);
        $sent = array_is_list($sent) ? $sent[0] : $sent;
        $this->assertSame($retrieved[0], $sent);
    }

    /**
     * @param list<Response> $responses
     * @param array<int, array<string, mixed>> $history
     */
    private function clientAnswering(array $responses, array &$history): MockServerClient
    {
        $stack = HandlerStack::create(new MockHandler($responses));
        $stack->push(Middleware::history($history));
        $client = new MockServerClient('localhost', 1080);
        $property = (new \ReflectionClass($client))->getProperty('httpClient');
        $property->setAccessible(true);
        $property->setValue($client, new GuzzleClient([
            'handler' => $stack,
            'http_errors' => false,
            'headers' => ['Content-Type' => 'application/json; charset=utf-8'],
        ]));

        return $client;
    }
}
