<?php

declare(strict_types=1);

namespace MockServer\Tests\Unit;

use GuzzleHttp\Client as GuzzleClient;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Middleware;
use GuzzleHttp\Psr7\Response;
use MockServer\Expectation;
use MockServer\ExpectationFilter;
use MockServer\HttpRequest;
use MockServer\MockServerClient;
use MockServer\RecordedExpectationsOptions;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * The ...ForResend methods (and generated PHP code) send back exactly what the server returned: an
 * empty JSON object stays {} and an empty JSON array stays [], since the server rejects [] for an
 * object field. The array methods keep decoding as json_decode(..., true).
 */
final class RetrievedExpectationResendTest extends TestCase
{
    /** As the server returns them: {} at several depths, empty arrays, and a {"0": ...} object. */
    private const EXPECTATIONS = <<<'JSON'
        [ {
          "httpRequest" : { },
          "httpResponse" : { "statusCode" : 200, "connectionOptions" : { } },
          "id" : "match-all", "priority" : 0,
          "timeToLive" : { "unlimited" : true }, "times" : { "unlimited" : true }
        }, {
          "httpLlmResponse" : {
            "provider" : "OPENAI", "model" : "gpt-4o",
            "completion" : { "generate" : { "outputTokens" : { }, "ttft" : { } } }
          },
          "httpRequest" : { "path" : "/llm", "headers" : [ ] },
          "id" : "llm", "metadata" : { }
        }, {
          "httpForwardWithFallback" : {
            "fallbackResponse" : { },
            "httpForward" : { "host" : "localhost", "port" : 1, "scheme" : "HTTP" }
          },
          "httpRequest" : { "path" : "/fwd" },
          "id" : "fwd"
        }, {
          "httpRequest" : { "path" : "/json", "body" : { "a" : { }, "b" : [ ] } },
          "httpResponse" : { "body" : { "x" : { }, "y" : [ ], "z" : { "0" : "q" }, "list" : [ { } ] } },
          "id" : "json"
        } ]
        JSON;

    /** The helper ExpectationToPhpSerializer emits at the top of generated PHP code. */
    private const GENERATED_DECODE = <<<'PHP'
        $decode = static function (string $json): array {
            $shape = static function ($value) use (&$shape) {
                if (is_array($value)) {
                    return array_map($shape, $value);
                }
                if ($value instanceof \stdClass) {
                    $array = array_map($shape, get_object_vars($value));
                    return array_is_list($array) ? (object) $array : $array;
                }
                return $value;
            };
            return (array) $shape(json_decode($json, false, 512, JSON_THROW_ON_ERROR));
        };
        PHP;

    /**
     * @param list<Response> $responses
     * @param array<int, array<string, mixed>> $history
     */
    private function client(array $responses, array &$history): MockServerClient
    {
        $handlerStack = HandlerStack::create(new MockHandler($responses));
        $handlerStack->push(Middleware::history($history));
        $client = new MockServerClient('localhost', 1080);
        $prop = (new \ReflectionClass($client))->getProperty('httpClient');
        $prop->setValue($client, new GuzzleClient([
            'handler' => $handlerStack,
            'http_errors' => false,
            'headers' => ['Content-Type' => 'application/json; charset=utf-8'],
        ]));
        return $client;
    }

    /**
     * Canonical JSON of a document: object keys sorted, {} and [] kept distinct.
     */
    private static function canon(string $json): string
    {
        return json_encode(self::sortObjects(json_decode($json, false, 512, JSON_THROW_ON_ERROR)), JSON_THROW_ON_ERROR);
    }

    private static function sortObjects(mixed $value): mixed
    {
        if (is_array($value)) {
            return array_map(self::sortObjects(...), $value);
        }
        if ($value instanceof \stdClass) {
            $properties = array_map(self::sortObjects(...), get_object_vars($value));
            ksort($properties);
            $sorted = new \stdClass();
            foreach ($properties as $key => $property) {
                $sorted->{$key} = $property;
            }
            return $sorted;
        }
        return $value;
    }

    /**
     * Send every expectation with upsertExpectation and assert each request body is exactly the
     * expectation the server returned.
     *
     * @param list<Expectation> $expectations
     */
    private function assertEachResentUnchanged(array $expectations): void
    {
        $returned = json_decode(self::EXPECTATIONS, false, 512, JSON_THROW_ON_ERROR);
        $this->assertCount(count($returned), $expectations);

        $history = [];
        $client = $this->client(
            array_map(static fn (): Response => new Response(201, [], '[]'), $expectations),
            $history,
        );
        foreach ($expectations as $expectation) {
            $this->assertInstanceOf(Expectation::class, $expectation);
            $client->upsertExpectation($expectation);
        }

        foreach ($returned as $index => $expected) {
            $this->assertSame(
                self::canon(json_encode([$expected], JSON_THROW_ON_ERROR)),
                self::canon((string) $history[$index]['request']->getBody()),
                "expectation {$index} was not re-sent as the server returned it",
            );
        }
    }

    /**
     * @return array<string, array{callable(MockServerClient): array, string}>
     */
    public static function forResendRetrievals(): array
    {
        return [
            'active' => [
                static fn (MockServerClient $c): array => $c->retrieveActiveExpectationsForResend(),
                'type=ACTIVE_EXPECTATIONS&format=JSON',
            ],
            'active with filter' => [
                static fn (MockServerClient $c): array => $c->retrieveActiveExpectationsForResend(
                    HttpRequest::request()->path('/api'),
                    ExpectationFilter::expectationFilter()->withMetadataKey('owner')->withLimit(10),
                ),
                'type=ACTIVE_EXPECTATIONS&format=JSON&metadataKey=owner&limit=10',
            ],
            'recorded' => [
                static fn (MockServerClient $c): array => $c->retrieveRecordedExpectationsForResend(),
                'type=RECORDED_EXPECTATIONS&format=JSON',
            ],
            'recorded with options' => [
                static fn (MockServerClient $c): array => $c->retrieveRecordedExpectationsForResend(
                    null,
                    RecordedExpectationsOptions::recordedExpectationsOptions()->withRepeatsAsScenarios(),
                ),
                'type=RECORDED_EXPECTATIONS&format=JSON&repeatsAsScenarios=true',
            ],
        ];
    }

    #[DataProvider('forResendRetrievals')]
    public function testForResendExpectationIsResentUnchanged(callable $retrieve, string $query): void
    {
        $history = [];
        $expectations = $retrieve($this->client([new Response(200, [], self::EXPECTATIONS)], $history));

        $this->assertSame('/mockserver/retrieve', $history[0]['request']->getUri()->getPath());
        $this->assertSame($query, $history[0]['request']->getUri()->getQuery());
        $this->assertEachResentUnchanged($expectations);
        $this->assertSame('/llm', $expectations[1]->getHttpRequest()?->getPath());
        $this->assertNotNull($expectations[0]->getHttpRequest());
    }

    /**
     * @return array<string, array{callable(MockServerClient): array}>
     */
    public static function arrayMethods(): array
    {
        return [
            'retrieveActiveExpectations' => [static fn (MockServerClient $c): array => $c->retrieveActiveExpectations()],
            'retrieveRecordedExpectations' => [static fn (MockServerClient $c): array => $c->retrieveRecordedExpectations()],
            'retrieveRecordedRequests' => [static fn (MockServerClient $c): array => $c->retrieveRecordedRequests()],
            'retrieveLogMessages' => [static fn (MockServerClient $c): array => $c->retrieveLogMessages()],
            'retrieveActiveExpectationsById' => [static fn (MockServerClient $c): array => $c->retrieveActiveExpectationsById('id')],
            'retrieveRecordedExpectationsById' => [static fn (MockServerClient $c): array => $c->retrieveRecordedExpectationsById('id')],
            'upsertExpectation' => [static fn (MockServerClient $c): array => $c->upsertExpectation(Expectation::fromArray(['id' => 'x']))],
            'importHar' => [static fn (MockServerClient $c): array => $c->importHar('{}')],
            'importPostmanCollection' => [static fn (MockServerClient $c): array => $c->importPostmanCollection('{}')],
            'wsdlExpectation' => [static fn (MockServerClient $c): array => $c->wsdlExpectation('<definitions/>')],
            'loadScenarios' => [static fn (MockServerClient $c): array => $c->loadScenarios()],
            'getLoadScenario' => [static fn (MockServerClient $c): array => $c->getLoadScenario('smoke')],
        ];
    }

    #[DataProvider('arrayMethods')]
    public function testArrayMethodsStillDecodeEmptyObjectsAsArrays(callable $call): void
    {
        $history = [];
        $result = $call($this->client([new Response(200, [], self::EXPECTATIONS)], $history));

        $this->assertSame(json_decode(self::EXPECTATIONS, true), $result);
        $this->assertSame([], $result[0]['httpRequest']);
    }

    public function testLoadScenarioDefinitionForResendIsResentUnchanged(): void
    {
        $definition = '{"name":"smoke","steps":[{"request":{}},{"request":{"path":"/a","headers":[]}}],'
            . '"profile":{"stages":[{"duration":"PT1S","vus":1}]},"labels":{}}';
        $history = [];
        $client = $this->client([
            new Response(200, [], '{"name":"smoke","state":"LOADED","definition":' . $definition . '}'),
            new Response(201, [], '{"name":"smoke","state":"LOADED"}'),
        ], $history);

        $entry = $client->getLoadScenarioForResend('smoke');
        $client->loadScenario($entry['definition']);

        $this->assertSame('/mockserver/loadScenario/smoke', $history[0]['request']->getUri()->getPath());
        $this->assertSame('LOADED', $entry['state']);
        $this->assertSame('/a', $entry['definition']['steps'][1]['request']['path']);
        $this->assertSame(self::canon($definition), self::canon((string) $history[1]['request']->getBody()));
    }

    public function testExpectationDecodedAsGeneratedPhpCodeDoesIsResentUnchanged(): void
    {
        $decode = eval('return (function () { ' . self::GENERATED_DECODE . ' return $decode; })();');
        $returned = json_decode(self::EXPECTATIONS, false, 512, JSON_THROW_ON_ERROR);

        $expectations = array_map(
            static fn (\stdClass $entry): Expectation => Expectation::fromArray(
                $decode(json_encode($entry, JSON_THROW_ON_ERROR | JSON_PRETTY_PRINT)),
            ),
            $returned,
        );

        $this->assertEachResentUnchanged($expectations);
        $this->assertSame('/llm', $expectations[1]->getHttpRequest()?->getPath());
        $this->assertSame([], $expectations[1]->getHttpRequest()?->getHeaders());
        $this->assertSame('OPENAI', $expectations[1]->toArray()['httpLlmResponse']['provider']);
        $this->assertNotNull($expectations[0]->getHttpRequest());
    }

    /**
     * @return array<string, array{callable(string): array}>
     */
    public static function objectDecodes(): array
    {
        return [
            'objects only where empty' => [static function (string $json): array {
                $decode = eval('return (function () { ' . self::GENERATED_DECODE . ' return $decode; })();');
                return $decode($json);
            }],
            'every object as stdClass' => [static fn (string $json): array => (array) json_decode($json, false)],
        ];
    }

    #[DataProvider('objectDecodes')]
    public function testTypedGettersReadJsonObjectsDecodedAsObjects(callable $decode): void
    {
        $json = '{"httpRequest":{"path":"/p","if":{"path":"/a"},"then":{},"else":{"method":"GET"},'
            . '"jwt":{"secret":"s"},"anyOf":[{"path":"/x"},{}],"body":{"type":"JSON","json":"{}"},'
            . '"headers":{"x":["1"]},"cookies":{},"socketAddress":{},"pathParameters":{"0":["v"]},'
            . '"specUrlOrPayload":{"0":"q"}}}';

        $request = Expectation::fromArray($decode($json))->getHttpRequest();

        $this->assertNotNull($request);
        $this->assertSame('/p', $request->getPath());
        $this->assertSame('/a', $request->getIfRequest()?->getPath());
        $this->assertNotNull($request->getThenRequest());
        $this->assertSame('GET', $request->getElseRequest()?->getMethod());
        $this->assertSame(['secret' => 's'], $request->getJwt());
        $this->assertCount(2, $request->getAnyOf() ?? []);
        $this->assertContainsOnlyInstancesOf(HttpRequest::class, $request->getAnyOf() ?? []);
        $this->assertSame('/x', $request->getAnyOf()[0]->getPath());
        $this->assertSame(['type' => 'JSON', 'json' => '{}'], $request->getBody());
        $this->assertSame(['x' => ['1']], $request->getHeaders());
        $this->assertSame(
            self::canon(json_encode(json_decode($json)->httpRequest, JSON_THROW_ON_ERROR)),
            self::canon(json_encode($request->toArray(), JSON_THROW_ON_ERROR)),
        );
    }

    public function testForResendOfEmptyOrNonJsonBodyIsEmptyList(): void
    {
        $history = [];
        $client = $this->client([new Response(200, [], ''), new Response(200, [], 'not json'), new Response(200, [], '{}')], $history);

        $this->assertSame([], $client->retrieveActiveExpectationsForResend());
        $this->assertSame([], $client->retrieveActiveExpectationsForResend());
        $this->assertSame([], $client->retrieveRecordedExpectationsForResend());
    }
}
