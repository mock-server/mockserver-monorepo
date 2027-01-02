<?php

declare(strict_types=1);

namespace MockServer\Tests\Unit;

use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Middleware;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Response;
use MockServer\Exception\ConnectionException;
use MockServer\Exception\FeatureNotEnabledException;
use MockServer\Exception\ServerErrorException;
use MockServer\Exception\VerificationException;
use MockServer\HttpRequest;
use MockServer\HttpResponse;
use MockServer\MockServerClient;
use MockServer\VerificationTimes;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * Every case in test-fixtures/errors, answered as a 10.x server answers it (JSON, because the client asks for it)
 * and as an older server does (text), reaches the caller as the same error with the server's own words.
 */
class ServerErrorFixturesTest extends TestCase
{
    /** @return array<string, array{array<string, mixed>}> */
    public static function fixtures(): array
    {
        $cases = [];
        $files = glob(__DIR__ . '/../../../test-fixtures/errors/*.json') ?: [];
        sort($files);
        foreach ($files as $file) {
            $cases[basename($file, '.json')] = [json_decode((string) file_get_contents($file), true, 512, JSON_THROW_ON_ERROR)];
        }
        self::assertNotEmpty($cases);
        return $cases;
    }

    /**
     * @param array<Response|\Throwable> $responses
     * @param array<array<string, mixed>> $history
     */
    private function client(array $responses, array &$history = []): MockServerClient
    {
        $stack = HandlerStack::create(new MockHandler($responses));
        $stack->push(Middleware::history($history));
        return new MockServerClient('localhost', 1080, '', false, ['handler' => $stack]);
    }

    /** @param array<string, mixed> $fixture */
    private static function operation(array $fixture): string
    {
        return ($fixture['operation'] ?? '') ?: $fixture['request']['method'] . ' ' . strtok($fixture['request']['path'], '?');
    }

    /** @param array<string, mixed> $fixture */
    private static function isVerify(array $fixture): bool
    {
        return in_array(self::operation($fixture), ['PUT /mockserver/verify', 'PUT /mockserver/verifySequence'], true);
    }

    /** @param array<string, mixed> $fixture */
    private static function sendsItsOwnCall(array $fixture): bool
    {
        return self::isVerify($fixture) || self::operation($fixture) === 'PUT /mockserver/expectation';
    }

    /**
     * The client's own call for the operation when the test has one; otherwise reset, a plain control-plane call whose
     * answer goes through the same transport and error factory as every other.
     *
     * @param array<string, mixed> $fixture
     */
    private function callFor(MockServerClient $client, array $fixture): \Throwable
    {
        try {
            match (self::operation($fixture)) {
                'PUT /mockserver/expectation' => $client->when(HttpRequest::request()->path('/orders'))->respond(HttpResponse::response()),
                'PUT /mockserver/verify' => $client->verify(HttpRequest::request()->method('GET')->path('/orders'), VerificationTimes::atLeast(1)),
                'PUT /mockserver/verifySequence' => $client->verifySequence(HttpRequest::request()->path('/login'), HttpRequest::request()->path('/orders')),
                default => $client->reset(),
            };
        } catch (\Throwable $thrown) {
            return $thrown;
        }
        self::fail('expected an error for ' . $fixture['description']);
    }

    /** @param array<string, mixed> $fixture */
    #[DataProvider('fixtures')]
    public function testJsonErrorCarriesTheServersText(array $fixture): void
    {
        $expected = $fixture['response'];
        $body = json_encode($expected['json'], JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE);
        $history = [];
        $client = $this->client([new Response($expected['status'], ['Content-Type' => 'application/json; charset=utf-8'], $body)], $history);

        $thrown = $this->callFor($client, $fixture);

        if (self::sendsItsOwnCall($fixture)) {
            $this->assertSame('application/json', $history[0]['request']->getHeaderLine('Accept'));
        }
        $this->assertSame($expected['json']['text'], $thrown->getMessage());
        if ($expected['status'] === 406 && self::isVerify($fixture)) {
            $this->assertInstanceOf(VerificationException::class, $thrown);
            return;
        }
        $this->assertInstanceOf(ServerErrorException::class, $thrown);
        /** @var ServerErrorException $thrown */
        $this->assertSame($expected['status'], $thrown->getStatus());
        $this->assertSame($expected['json']['kind'], $thrown->getKind());
        $this->assertSame($expected['json']['fix'] ?? null, $thrown->getFix());
        $this->assertSame($body, $thrown->getBody());
        $this->assertSame($expected['json'], json_decode($thrown->getBody(), true, 512, JSON_THROW_ON_ERROR));
        $this->assertSame($expected['json']['problems'] ?? [], $thrown->getProblems());
    }

    /** @param array<string, mixed> $fixture */
    #[DataProvider('fixtures')]
    public function testTextErrorFromAnOlderServerIsUsedAsSent(array $fixture): void
    {
        $expected = $fixture['response'];
        $client = $this->client([new Response($expected['status'], ['Content-Type' => $expected['contentTypeWithoutAccept']], $expected['text'])]);

        $thrown = $this->callFor($client, $fixture);

        $this->assertSame($expected['text'], $thrown->getMessage());
        if ($expected['status'] === 406 && self::isVerify($fixture)) {
            $this->assertInstanceOf(VerificationException::class, $thrown);
            return;
        }
        $this->assertInstanceOf(ServerErrorException::class, $thrown);
        /** @var ServerErrorException $thrown */
        $this->assertSame($expected['status'], $thrown->getStatus());
        $this->assertNull($thrown->getKind());
        $this->assertSame([], $thrown->getProblems());
        $this->assertNull($thrown->getFix());
        $this->assertSame($expected['text'], $thrown->getBody());
    }

    public function testAnErrorWithNoBodyNamesItsStatus(): void
    {
        $client = $this->client([new Response(404)]);

        try {
            $client->verify(HttpRequest::request()->path('/orders'));
            $this->fail('expected an error');
        } catch (ServerErrorException $e) {
            $this->assertSame('HTTP 404', $e->getMessage());
            $this->assertSame(404, $e->getStatus());
            $this->assertSame('', $e->getBody());
        }
    }

    public function testAVerifyPassesOnlyOn202(): void
    {
        foreach (['verify', 'verifySequence'] as $call) {
            $client = $this->client([new Response(200)]);
            try {
                $call === 'verify'
                    ? $client->verify(HttpRequest::request()->path('/orders'))
                    : $client->verifySequence(HttpRequest::request()->path('/orders'));
                $this->fail("expected {$call} to fail on a 200");
            } catch (VerificationException $e) {
                $this->fail("a 200 is not a failed verification: {$e->getMessage()}");
            } catch (ServerErrorException $e) {
                $this->assertSame(200, $e->getStatus());
                $this->assertSame('HTTP 200', $e->getMessage());
            }
        }
    }

    public function testALongErrorBodyIsCutAndMarked(): void
    {
        $max = ServerErrorException::MAX_ERROR_BODY;
        $error = ServerErrorException::fromResponse(500, str_repeat('x', $max + 10));
        $this->assertSame(str_repeat('x', $max) . "\n[truncated by the client]", $error->getMessage());
        $this->assertSame(str_repeat('x', $max) . "\n[truncated by the client]", $error->getBody());

        $exact = ServerErrorException::fromResponse(500, str_repeat('x', $max));
        $this->assertSame(str_repeat('x', $max), $exact->getMessage());
        $this->assertSame(str_repeat('x', $max), $exact->getBody());

        $split = ServerErrorException::fromResponse(500, str_repeat('x', $max - 1) . "\u{e9}");
        $this->assertSame(str_repeat('x', $max - 1) . "\n[truncated by the client]", $split->getBody());
    }

    public function testAnOlderServersJsonErrorFieldIsTheMessage(): void
    {
        $client = $this->client([new Response(403, [], '{"error":"load generation not enabled"}')]);

        try {
            $client->startLoadScenarios('smoke');
            $this->fail('expected an error');
        } catch (FeatureNotEnabledException $e) {
            $this->assertInstanceOf(ServerErrorException::class, $e);
            $this->assertSame('load generation not enabled', $e->getMessage());
            $this->assertSame(403, $e->getStatus());
        }
    }

    public function testAConnectionFailureIsNotAServerError(): void
    {
        $client = $this->client([new ConnectException('Connection refused', new Request('PUT', '/mockserver/verify'))]);

        try {
            $client->verify(HttpRequest::request()->path('/orders'));
            $this->fail('expected an error');
        } catch (ServerErrorException $e) {
            $this->fail('a connection failure is not a server error');
        } catch (ConnectionException $e) {
            $this->assertStringContainsString('Failed to connect to MockServer', $e->getMessage());
        }
    }

    public function testATimeoutIsNotReportedAsAFailureToConnect(): void
    {
        $client = $this->client([new ConnectException('cURL error 28: Operation timed out', new Request('PUT', '/mockserver/verify'), null, ['errno' => 28])]);

        try {
            $client->verify(HttpRequest::request()->path('/orders'));
            $this->fail('expected an error');
        } catch (ConnectionException $e) {
            $this->assertStringContainsString('did not answer in time', $e->getMessage());
        }
    }

    public function testACallersOwnAcceptHeaderIsKept(): void
    {
        $history = [];
        $stack = HandlerStack::create(new MockHandler([new Response(202)]));
        $stack->push(Middleware::history($history));
        $client = new MockServerClient('localhost', 1080, '', false, ['handler' => $stack, 'headers' => ['accept' => 'text/plain']]);

        $client->verify(HttpRequest::request()->path('/orders'));

        $this->assertSame('text/plain', $history[0]['request']->getHeaderLine('Accept'));
    }
}
