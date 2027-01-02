<?php

declare(strict_types=1);

namespace MockServer\Tests\Integration;

use MockServer\Expectation;
use MockServer\HttpForward;
use MockServer\HttpForwardWithFallback;
use MockServer\HttpRequest;
use MockServer\HttpResponse;
use MockServer\Llm\Completion;
use MockServer\Llm\CompletionGeneration;
use MockServer\Llm\HttpLlmResponse;
use MockServer\MockServerClient;
use MockServer\Times;
use MockServer\VerificationTimes;
use PHPUnit\Framework\TestCase;

/**
 * Integration tests that require a running MockServer instance.
 *
 * Set the MOCKSERVER_URL environment variable to enable these tests.
 * Example: MOCKSERVER_URL=http://localhost:1080 vendor/bin/phpunit --testsuite Integration
 *
 * If MOCKSERVER_URL is not set, all tests in this class are skipped.
 */
class MockServerIntegrationTest extends TestCase
{
    private ?MockServerClient $client = null;

    protected function setUp(): void
    {
        $url = getenv('MOCKSERVER_URL');
        if ($url === false || $url === '') {
            // A skip reports green, which is indistinguishable from a pass.
            // CI sets MOCKSERVER_REQUIRE_SERVER=true so a missing server fails
            // the build loudly instead of quietly testing nothing.
            if (getenv('MOCKSERVER_REQUIRE_SERVER') === 'true') {
                self::fail('MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_URL is not set — refusing to skip.');
            }
            $this->markTestSkipped('MOCKSERVER_URL environment variable not set — skipping integration tests.');
        }

        $parsed = parse_url($url);
        $host = $parsed['host'] ?? 'localhost';
        $port = $parsed['port'] ?? 1080;
        $secure = ($parsed['scheme'] ?? 'http') === 'https';
        $contextPath = trim($parsed['path'] ?? '', '/');

        $this->client = new MockServerClient($host, $port, $contextPath, $secure);

        // Reset before each test for isolation
        $this->client->reset();
    }

    protected function tearDown(): void
    {
        if ($this->client !== null) {
            try {
                $this->client->reset();
            } catch (\Throwable) {
                // Best effort cleanup
            }
        }
    }

    public function testServerHasStarted(): void
    {
        $this->assertTrue($this->client->hasStarted(3, 1.0));
    }

    public function testStatus(): void
    {
        $status = $this->client->status();
        $this->assertArrayHasKey('ports', $status);
        $this->assertNotEmpty($status['ports']);
    }

    public function testCreateExpectationAndVerify(): void
    {
        // Create expectation
        $this->client->when(
            HttpRequest::request()->method('GET')->path('/integration-test')
        )->respond(
            HttpResponse::response()->statusCode(200)->body('integration-response')
        );

        // Make a real request to the mock
        $guzzle = new \GuzzleHttp\Client(['http_errors' => false]);
        $response = $guzzle->get($this->client->getBaseUri() . '/integration-test');

        $this->assertSame(200, $response->getStatusCode());
        $this->assertSame('integration-response', (string) $response->getBody());

        // Verify the request was received
        $this->client->verify(
            HttpRequest::request()->method('GET')->path('/integration-test'),
            VerificationTimes::exactly(1)
        );
    }

    public function testVerifyWithoutTimesMeansAtLeastOnce(): void
    {
        $this->client->when(
            HttpRequest::request()->method('GET')->path('/verify-default')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $guzzle = new \GuzzleHttp\Client(['http_errors' => false]);
        $guzzle->get($this->client->getBaseUri() . '/verify-default');
        $guzzle->get($this->client->getBaseUri() . '/verify-default');

        $this->client->verify(HttpRequest::request()->method('GET')->path('/verify-default'));
        $this->addToAssertionCount(1);
    }

    public function testVerifyWithoutTimesFailsWhenNeverReceived(): void
    {
        $this->expectException(\MockServer\Exception\VerificationException::class);
        $this->client->verify(HttpRequest::request()->method('GET')->path('/verify-default-never'));
    }

    public function testCreateTimeLimitedExpectation(): void
    {
        $this->client->when(
            HttpRequest::request()->method('GET')->path('/once-only'),
            Times::once()
        )->respond(
            HttpResponse::response()->statusCode(200)->body('first')
        );

        $guzzle = new \GuzzleHttp\Client(['http_errors' => false]);

        // First call should match
        $response1 = $guzzle->get($this->client->getBaseUri() . '/once-only');
        $this->assertSame(200, $response1->getStatusCode());
        $this->assertSame('first', (string) $response1->getBody());

        // Second call should not match (404 from MockServer)
        $response2 = $guzzle->get($this->client->getBaseUri() . '/once-only');
        $this->assertSame(404, $response2->getStatusCode());
    }

    public function testVerifySequence(): void
    {
        $this->client->when(
            HttpRequest::request()->path('/seq-a')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $this->client->when(
            HttpRequest::request()->path('/seq-b')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $guzzle = new \GuzzleHttp\Client(['http_errors' => false]);
        $guzzle->get($this->client->getBaseUri() . '/seq-a');
        $guzzle->get($this->client->getBaseUri() . '/seq-b');

        // Should pass — requests received in this order
        $this->client->verifySequence(
            HttpRequest::request()->path('/seq-a'),
            HttpRequest::request()->path('/seq-b')
        );

        // Should fail — wrong order
        $this->expectException(\MockServer\Exception\VerificationException::class);
        $this->client->verifySequence(
            HttpRequest::request()->path('/seq-b'),
            HttpRequest::request()->path('/seq-a')
        );
    }

    public function testClear(): void
    {
        $this->client->when(
            HttpRequest::request()->path('/to-clear')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $this->client->clear(HttpRequest::request()->path('/to-clear'));

        // After clear, the expectation should be gone
        $expectations = $this->client->retrieveActiveExpectations(
            HttpRequest::request()->path('/to-clear')
        );
        $this->assertEmpty($expectations);
    }

    public function testRetrieveRecordedRequests(): void
    {
        $this->client->when(
            HttpRequest::request()->path('/recorded')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $guzzle = new \GuzzleHttp\Client(['http_errors' => false]);
        $guzzle->get($this->client->getBaseUri() . '/recorded');

        $requests = $this->client->retrieveRecordedRequests(
            HttpRequest::request()->path('/recorded')
        );
        $this->assertNotEmpty($requests);
    }

    public function testRetrieveActiveExpectations(): void
    {
        $this->client->when(
            HttpRequest::request()->path('/active-check')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $expectations = $this->client->retrieveActiveExpectations();
        $this->assertNotEmpty($expectations);
    }

    public function testRetrievedExpectationsAreResentUnchanged(): void
    {
        $expectations = [
            (new Expectation())->httpRequest(HttpRequest::request())->httpResponse(HttpResponse::response()->statusCode(200)),
            (new Expectation())->httpRequest(HttpRequest::request()->path('/llm'))->httpLlmResponse(
                HttpLlmResponse::llmResponse()->withProvider('OPENAI')->withModel('gpt-4o')
                    ->withCompletion(Completion::completion()->withGenerate(CompletionGeneration::generation())),
            ),
            (new Expectation())->httpRequest(HttpRequest::request()->path('/fallback'))->httpForwardWithFallback(
                HttpForwardWithFallback::forward(HttpForward::forward()->host('localhost')->port(1), HttpResponse::response()),
            ),
            (new Expectation())->httpRequest(HttpRequest::request()->path('/json'))->httpResponse(
                HttpResponse::response()->jsonBody('{"x":{},"y":[],"z":{"0":"q"},"list":[{}]}'),
            ),
        ];
        foreach ($expectations as $expectation) {
            $this->client->upsertExpectation($expectation);
        }
        $returned = $this->retrieveActiveExpectationsJson();
        $this->assertStringContainsString('"generate":{}', $returned);
        $this->assertStringContainsString('"fallbackResponse":{}', $returned);

        $retrieved = $this->client->retrieveActiveExpectationsForResend();
        $this->assertContains([], array_column($this->client->retrieveActiveExpectations(), 'httpRequest'));
        $this->client->reset();
        foreach ($retrieved as $expectation) {
            $this->client->upsertExpectation($expectation);
        }

        $this->assertSame($returned, $this->retrieveActiveExpectationsJson());
    }

    public function testGeneratedPhpCodeRecreatesExpectationsUnchanged(): void
    {
        $this->client->when(HttpRequest::request())->respond(HttpResponse::response()->statusCode(200));
        $this->client->upsertExpectation((new Expectation())->httpRequest(HttpRequest::request()->path('/llm'))->httpLlmResponse(
            HttpLlmResponse::llmResponse()->withProvider('OPENAI')->withModel('gpt-4o')
                ->withCompletion(Completion::completion()->withGenerate(CompletionGeneration::generation())),
        ));
        $returned = $this->retrieveActiveExpectationsJson();
        $code = $this->client->retrieveExpectationsAsCode('php');
        $this->assertStringContainsString('Expectation::fromArray($decode(<<<\'JSON\'', $code);

        $this->client->reset();
        // run the generated statements against this test's server instead of localhost:1080
        $client = $this->client;
        $statements = preg_replace(
            ['/^<\?php\s*/', '/^\$client = new MockServerClient\(.*\);$/m'],
            ['', ''],
            $code,
        );
        eval($statements);

        $this->assertSame($returned, $this->retrieveActiveExpectationsJson());
    }

    /**
     * The active expectations as the server returns them: canonical JSON, object keys sorted,
     * {} and [] kept distinct.
     */
    private function retrieveActiveExpectationsJson(): string
    {
        $response = (new \GuzzleHttp\Client(['http_errors' => false]))->put(
            $this->client->getBaseUri() . '/mockserver/retrieve?type=ACTIVE_EXPECTATIONS&format=JSON',
        );
        $this->assertSame(200, $response->getStatusCode());
        $sort = static function (mixed $value) use (&$sort): mixed {
            if (is_array($value)) {
                return array_map($sort, $value);
            }
            if ($value instanceof \stdClass) {
                $properties = array_map($sort, get_object_vars($value));
                ksort($properties);
                return (object) $properties;
            }
            return $value;
        };
        return json_encode($sort(json_decode((string) $response->getBody(), false, 512, JSON_THROW_ON_ERROR)), JSON_THROW_ON_ERROR);
    }

    public function testReset(): void
    {
        $this->client->when(
            HttpRequest::request()->path('/will-be-reset')
        )->respond(
            HttpResponse::response()->statusCode(200)
        );

        $this->client->reset();

        $expectations = $this->client->retrieveActiveExpectations();
        $this->assertEmpty($expectations);
    }

    public function testMistypedFieldReachesTheServerWhichNamesItWithAHint(): void
    {
        $expectation = Expectation::fromArray(['httpRequest' => ['paht' => '/x'], 'httpResponse' => ['statusCode' => 200]]);

        try {
            $this->client->upsertExpectation($expectation);
            self::fail('the server accepted an expectation with a mistyped field');
        } catch (\MockServer\Exception\ServerErrorException $error) {
            $this->assertSame(400, $error->getStatus());
            $this->assertSame('INVALID_EXPECTATION', $error->getKind());
            $problems = array_values(array_filter(
                $error->getProblems(),
                // upsertExpectation may send a list, so the field can be located in its first element.
                static fn (array $p): bool => in_array($p['location'] ?? null, ['$.httpRequest.paht', '$[0].httpRequest.paht'], true),
            ));
            $this->assertCount(1, $problems);
            $this->assertStringContainsString('did you mean "path"?', $problems[0]['hint'] ?? '');
        }
    }
}
