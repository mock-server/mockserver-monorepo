<?php

declare(strict_types=1);

namespace MockServer\Tests\Unit;

use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Middleware;
use GuzzleHttp\Psr7\Response;
use MockServer\AgentCheckResult;
use MockServer\Exception\ServerErrorException;
use MockServer\Exception\VerificationException;
use MockServer\MockServerClient;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * Every case in test-fixtures/agent-runs: the client sends the check as given, check* returns a 202 and a 406 alike,
 * verify* throws a 406 as a failed verification in the server's words, and any other answer throws the server's error.
 */
class AgentRunFixturesTest extends TestCase
{
    private const METHODS = [
        'verifyAgentRun' => ['verifyAgentRun', 'checkAgentRun'],
        'verifyToolCall' => ['verifyToolCall', 'checkToolCall'],
        'verifyCostBudget' => ['verifyCostBudget', 'checkCostBudget'],
        'verifyStructuredOutput' => ['verifyStructuredOutput', 'checkStructuredOutput'],
    ];

    /** @return array<string, array<string, mixed>> */
    private static function cases(): array
    {
        $cases = [];
        $files = glob(__DIR__ . '/../../../test-fixtures/agent-runs/*.json') ?: [];
        sort($files);
        foreach ($files as $file) {
            $cases[basename($file, '.json')] = json_decode((string) file_get_contents($file), true, 512, JSON_THROW_ON_ERROR);
        }
        return $cases;
    }

    /** @return array<string, array{array<string, mixed>}> */
    public static function checkFixtures(): array
    {
        $provided = [];
        foreach (self::cases() as $name => $fixture) {
            if ($fixture['request']['path'] !== '/mockserver/llm/explainAgentRun') {
                $provided[$name] = [$fixture];
            }
        }
        self::assertNotEmpty($provided);
        return $provided;
    }

    /** @return array<string, mixed> */
    private static function fixture(string $name): array
    {
        return self::cases()[$name];
    }

    /** @param array<array<string, mixed>> $history */
    private function client(int $status, string $body, array &$history = []): MockServerClient
    {
        $stack = HandlerStack::create(new MockHandler([new Response($status, ['Content-Type' => 'application/json'], $body)]));
        $stack->push(Middleware::history($history));
        return new MockServerClient('localhost', 1080, '', false, ['handler' => $stack]);
    }

    /** @param array<string, mixed> $fixture */
    private static function raw(array $fixture): string
    {
        return json_encode($fixture['response']['json'], JSON_THROW_ON_ERROR);
    }

    /**
     * @param array<string, mixed> $fixture
     * @param array<array<string, mixed>> $history
     */
    private function assertSent(array $fixture, array $history): void
    {
        $this->assertCount(1, $history);
        $request = $history[0]['request'];
        $this->assertSame($fixture['request']['method'], $request->getMethod());
        $this->assertSame($fixture['request']['path'], $request->getUri()->getPath());
        $this->assertSame('application/json', $request->getHeaderLine('Accept'));
        $this->assertEquals($fixture['request']['body'], json_decode((string) $request->getBody(), true, 512, JSON_THROW_ON_ERROR));
    }

    /** @param array<string, mixed> $json */
    private static function serverText(array $json, string $raw): string
    {
        foreach (['text', 'message', 'error'] as $field) {
            if (isset($json[$field]) && is_string($json[$field])) {
                return $json[$field];
            }
        }
        return $raw;
    }

    /** @param array<string, mixed> $json */
    private static function verdictText(array $json, string $raw): string
    {
        return isset($json['text']) && is_string($json['text']) ? $json['text'] : $raw;
    }

    private static function endpoint(array $fixture): string
    {
        return substr($fixture['request']['path'], strlen('/mockserver/llm/'));
    }

    public function testReadsEveryFixture(): void
    {
        $this->assertGreaterThanOrEqual(14, count(self::cases()));
    }

    /** @param array<string, mixed> $fixture */
    #[DataProvider('checkFixtures')]
    public function testCheckReturnsAPassAndAFailAndThrowsAnythingElse(array $fixture): void
    {
        $status = $fixture['response']['status'];
        $json = $fixture['response']['json'];
        $raw = self::raw($fixture);
        $history = [];
        $client = $this->client($status, $raw, $history);
        $method = self::METHODS[self::endpoint($fixture)][1];
        if (in_array($status, [202, 406], true)) {
            $result = $client->$method($fixture['request']['body']);
            $this->assertInstanceOf(AgentCheckResult::class, $result);
            $this->assertSame($status, $result->status);
            $this->assertSame($status === 202, $result->passed);
            $this->assertEquals($json, $result->body);
            $this->assertSame($json['result'], $result->result);
            $this->assertSame($json['summary'], $result->summary);
            $this->assertSame($json['text'], $result->text);
            $this->assertSame($json['problems'], $result->problems);
        } else {
            try {
                $client->$method($fixture['request']['body']);
                $this->fail('expected a ServerErrorException');
            } catch (ServerErrorException $e) {
                $this->assertSame($status, $e->getStatus());
                $this->assertSame(self::serverText($json, $raw), $e->getMessage());
            }
        }
        $this->assertSent($fixture, $history);
    }

    /** @param array<string, mixed> $fixture */
    #[DataProvider('checkFixtures')]
    public function testVerifyReturnsAPassAndThrowsAnythingElse(array $fixture): void
    {
        $status = $fixture['response']['status'];
        $json = $fixture['response']['json'];
        $raw = self::raw($fixture);
        $history = [];
        $client = $this->client($status, $raw, $history);
        $method = self::METHODS[self::endpoint($fixture)][0];
        try {
            $result = $client->$method($fixture['request']['body']);
            $this->assertSame(202, $status, 'only a 202 returns');
            $this->assertSame([202, true], [$result->status, $result->passed]);
            $this->assertEquals($json, $result->body);
        } catch (VerificationException $e) {
            $this->assertSame(406, $status);
            $this->assertSame(self::verdictText($json, $raw), $e->getMessage());
            $this->assertSame($raw, $e->getBody());
        } catch (ServerErrorException $e) {
            $this->assertNotContains($status, [202, 406]);
            $this->assertSame($status, $e->getStatus());
            $this->assertSame(self::serverText($json, $raw), $e->getMessage());
        }
        $this->assertSent($fixture, $history);
    }

    public function testExplainAgentRunReturnsTheSummary(): void
    {
        $fixture = self::fixture('explainAgentRun');
        $history = [];
        $client = $this->client(200, self::raw($fixture), $history);
        $this->assertEquals($fixture['response']['json'], $client->explainAgentRun($fixture['request']['body']));
        $this->assertSent($fixture, $history);
    }

    public function testAnInconclusiveRunThrowsWithTheVerdictsText(): void
    {
        $fixture = self::fixture('verifyAgentRun-inconclusive');
        $raw = self::raw($fixture);
        try {
            $this->client(406, $raw)->verifyAgentRun($fixture['request']['body']);
            $this->fail('expected a VerificationException');
        } catch (VerificationException $e) {
            $this->assertSame($fixture['response']['json']['text'], $e->getMessage());
            $this->assertStringStartsWith('INCONCLUSIVE: ', $e->getMessage());
            $this->assertSame($raw, $e->getBody());
        }
    }

    public function testAnInconclusiveCostBudgetThrowsAndChecksAsNotPassed(): void
    {
        $fixture = self::fixture('verifyCostBudget-inconclusive');
        $raw = self::raw($fixture);
        try {
            $this->client(406, $raw)->verifyCostBudget($fixture['request']['body']);
            $this->fail('expected a VerificationException');
        } catch (VerificationException $e) {
            $this->assertStringStartsWith('INCONCLUSIVE:', $e->getMessage());
            $this->assertSame($raw, $e->getBody());
        }
        $result = $this->client(406, $raw)->checkCostBudget($fixture['request']['body']);
        $this->assertSame('INCONCLUSIVE', $result->result);
        $this->assertFalse($result->passed);
        $this->assertSame('INCOMPLETE_EVIDENCE', $result->problems[0]['kind']);
        $this->assertSame($fixture['response']['json']['problems'][0]['hint'], $result->problems[0]['hint']);
        $this->assertTrue($result->body['withinBudget']);
    }

    public function testAFailedToolCallThrowsWithTheVerdictsTextNotItsMessageField(): void
    {
        $fixture = self::fixture('verifyToolCall-fail');
        $this->expectException(VerificationException::class);
        $this->expectExceptionMessage($fixture['response']['json']['text']);
        $this->expectExceptionMessageMatches('/^FAIL: cancel was not called\n- /');
        $this->client(406, self::raw($fixture))->verifyToolCall($fixture['request']['body']);
    }

    public function testA406WithNoTextThrowsWithTheWholeBody(): void
    {
        $raw = '{"result":"FAIL","passed":false,"message":"older wording"}';
        try {
            $this->client(406, $raw)->verifyToolCall(['toolName' => 'cancel']);
            $this->fail('expected a VerificationException');
        } catch (VerificationException $e) {
            $this->assertSame($raw, $e->getMessage());
            $this->assertSame($raw, $e->getBody());
        }
    }

    public function testAnEmpty406ThrowsAsHttp406(): void
    {
        $this->expectException(VerificationException::class);
        $this->expectExceptionMessage('HTTP 406');
        $this->client(406, '')->verifyAgentRun(new \stdClass());
    }

    public function testAnInvalidCheckThrowsTheServers400FromBothForms(): void
    {
        $fixture = self::fixture('verifyAgentRun-partial-run');
        foreach (['verifyAgentRun', 'checkAgentRun'] as $method) {
            try {
                $this->client(400, self::raw($fixture))->$method($fixture['request']['body']);
                $this->fail('expected a ServerErrorException');
            } catch (ServerErrorException $e) {
                $this->assertSame(400, $e->getStatus());
                $this->assertSame($fixture['response']['json']['text'], $e->getMessage());
                $this->assertSame('INVALID_REQUEST', $e->getKind());
            }
        }
    }

    public function testANewerServersVerdictIsKeptWholeAndNotPassed(): void
    {
        $fixture = self::fixture('verifyAgentRun-newer-server');
        $result = $this->client(406, self::raw($fixture))->checkAgentRun($fixture['request']['body']);
        $this->assertFalse($result->passed);
        $this->assertSame('PARTIAL', $result->result);
        $this->assertStringStartsWith('PARTIAL: ', (string) $result->text);
        $this->assertSame('LOOPED_TOOL', $result->problems[1]['kind']);
        $this->assertSame('PARTIAL', $result->body['result']);
        $this->assertSame('LOOPED_TOOL', $result->body['problems'][1]['kind']);
        $this->assertSame('HIGH', $result->body['problems'][0]['severity']);
        $this->assertSame(1, $result->body['observed']['retries']);
        $this->assertSame(0.4, $result->body['confidence']);
    }

    public function testA200IsNotAPass(): void
    {
        foreach (['verifyAgentRun', 'checkAgentRun'] as $method) {
            try {
                $this->client(200, '')->$method(['run' => ['source' => 'header']]);
                $this->fail('expected a ServerErrorException');
            } catch (ServerErrorException $e) {
                $this->assertSame(200, $e->getStatus());
                $this->assertSame('HTTP 200', $e->getMessage());
            }
        }
    }

    public function testA406ThatIsNotJsonThrowsWithTheBody(): void
    {
        try {
            $this->client(406, 'not a verdict')->checkAgentRun(new \stdClass());
            $this->fail('expected a ServerErrorException');
        } catch (ServerErrorException $e) {
            $this->assertSame(406, $e->getStatus());
            $this->assertSame('not a verdict', $e->getMessage());
        }
    }

    /** @return array<string, array{\stdClass}> */
    public static function emptyAndZeroCases(): array
    {
        $file = __DIR__ . '/../../../test-fixtures/agent-runs/requests/empty-and-zero-values.json';
        $provided = [];
        foreach (json_decode((string) file_get_contents($file), false, 512, JSON_THROW_ON_ERROR)->cases as $case) {
            $provided[$case->name] = [$case];
        }
        self::assertNotEmpty($provided);
        return $provided;
    }

    /**
     * The check as a PHP caller writes it: arrays, with new \stdClass() for an empty JSON object, and [] for a
     * check that sets nothing.
     */
    private static function asWritten(mixed $json, bool $top = false): mixed
    {
        if ($json instanceof \stdClass) {
            $fields = get_object_vars($json);
            if ($fields === [] && !$top) {
                return new \stdClass();
            }
            return array_map(static fn ($value) => self::asWritten($value), $fields);
        }
        return is_array($json) ? array_map(static fn ($value) => self::asWritten($value), $json) : $json;
    }

    /** JSON decoded with objects kept apart from lists, and 0.0 compared as 0 */
    private static function normalised(mixed $json): mixed
    {
        if ($json instanceof \stdClass) {
            $fields = array_map(static fn ($value) => self::normalised($value), get_object_vars($json));
            ksort($fields);
            return ['{}' => $fields];
        }
        if (is_array($json)) {
            return array_map(static fn ($value) => self::normalised($value), $json);
        }
        return is_float($json) && floor($json) === $json ? (int) $json : $json;
    }

    #[DataProvider('emptyAndZeroCases')]
    public function testEmptyAndZeroValuesAreSentAsWritten(\stdClass $case): void
    {
        $explain = $case->check === 'explainAgentRun';
        $checks = [self::asWritten($case->body, true)];
        if (get_object_vars($case->body) === []) {
            $checks[] = new \stdClass();
        }
        foreach ($checks as $check) {
            $history = [];
            $client = $explain
                ? $this->client(200, '{}', $history)
                : $this->client(202, '{"result":"PASS","passed":true,"problems":[]}', $history);
            $explain ? $client->explainAgentRun($check) : $client->{self::METHODS[$case->check][1]}($check);
            $this->assertCount(1, $history);
            $this->assertSame('/mockserver/llm/' . $case->check, $history[0]['request']->getUri()->getPath());
            $this->assertSame(
                self::normalised($case->body),
                self::normalised(json_decode((string) $history[0]['request']->getBody(), false, 512, JSON_THROW_ON_ERROR)),
            );
        }
    }
}
