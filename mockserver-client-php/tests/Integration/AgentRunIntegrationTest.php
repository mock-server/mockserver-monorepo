<?php

declare(strict_types=1);

namespace MockServer\Tests\Integration;

use GuzzleHttp\Client as GuzzleClient;
use MockServer\Exception\VerificationException;
use MockServer\MockServerClient;
use PHPUnit\Framework\TestCase;

/**
 * The agent-run checks against a running MockServer (MOCKSERVER_URL, as the other integration tests): each test
 * records one OpenAI agent run under a run value of its own, then checks it. Never resets or clears the server.
 */
class AgentRunIntegrationTest extends TestCase
{
    private const COMPLETIONS = '/v1/chat/completions';

    private MockServerClient $client;

    /** @var array<string, string> */
    private array $run;

    protected function setUp(): void
    {
        $url = getenv('MOCKSERVER_URL');
        if ($url === false || $url === '') {
            if (getenv('MOCKSERVER_REQUIRE_SERVER') === 'true') {
                self::fail('MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_URL is not set — refusing to skip.');
            }
            $this->markTestSkipped('MOCKSERVER_URL environment variable not set — skipping integration tests.');
        }
        $parsed = parse_url($url);
        $host = $parsed['host'] ?? 'localhost';
        $port = $parsed['port'] ?? 1080;
        $secure = ($parsed['scheme'] ?? 'http') === 'https';
        $this->client = new MockServerClient($host, $port, trim($parsed['path'] ?? '', '/'), $secure);
        $this->run = ['source' => 'header', 'name' => 'x-eval-run', 'value' => 'php-' . bin2hex(random_bytes(12))];
        $this->recordRun(new GuzzleClient(['base_uri' => rtrim($url, '/') . '/', 'http_errors' => false]));
    }

    private function recordRun(GuzzleClient $http): void
    {
        $replies = [
            ['role' => 'assistant', 'content' => null, 'tool_calls' => [['id' => 'call_1', 'type' => 'function',
                'function' => ['name' => 'search', 'arguments' => json_encode(['city' => 'Paris'])]]]],
            ['role' => 'assistant', 'content' => json_encode(['hotel' => 'Ritz'])],
        ];
        $expectations = [];
        foreach ($replies as $turn => $reply) {
            $completion = ['id' => 'chatcmpl-' . ($turn + 1), 'object' => 'chat.completion', 'created' => $turn + 1,
                'model' => 'gpt-4o',
                'choices' => [['index' => 0, 'message' => $reply,
                    'finish_reason' => isset($reply['tool_calls']) ? 'tool_calls' : 'stop']],
                'usage' => ['prompt_tokens' => 1000 + 100 * $turn, 'completion_tokens' => 50,
                    'total_tokens' => 1050 + 100 * $turn]];
            $expectations[] = ['priority' => 100 - $turn, 'times' => ['remainingTimes' => 1],
                'httpRequest' => ['method' => 'POST', 'path' => self::COMPLETIONS,
                    'headers' => ['x-eval-run' => [$this->run['value']]]],
                'httpResponse' => ['headers' => ['content-type' => ['application/json']],
                    'body' => json_encode($completion)]];
        }
        $created = $http->put('mockserver/expectation', ['body' => json_encode($expectations)]);
        self::assertSame(201, $created->getStatusCode(), (string) $created->getBody());
        $question = ['role' => 'user', 'content' => 'Book a hotel in Paris'];
        $turns = [[$question], [$question, $replies[0], ['role' => 'tool', 'tool_call_id' => 'call_1', 'content' => 'Ritz, 300 EUR']]];
        foreach ($turns as $messages) {
            $answer = $http->post(ltrim(self::COMPLETIONS, '/'), [
                'body' => json_encode(['model' => 'gpt-4o', 'messages' => $messages]),
                'headers' => ['Content-Type' => 'application/json', 'x-eval-run' => $this->run['value']],
            ]);
            self::assertSame(200, $answer->getStatusCode());
        }
    }

    public function testVerifyAgentRunPassesWhenTheRunCalledSearch(): void
    {
        $result = $this->client->verifyAgentRun(['run' => $this->run, 'expectedTools' => [['name' => 'search']]]);
        $this->assertSame([202, true, 'PASS'], [$result->status, $result->passed, $result->body['result']]);
        $this->assertSame('PASS', $result->result);
        $this->assertStringStartsWith('PASS: ', (string) $result->text);
    }

    public function testCheckAgentRunReportsAMissingCall(): void
    {
        $result = $this->client->checkAgentRun(['run' => $this->run, 'expectedTools' => [['name' => 'book']]]);
        $this->assertSame([406, false], [$result->status, $result->passed]);
        $this->assertContains('MISSING_CALL', array_column($result->body['problems'], 'kind'));
    }

    public function testVerifyAgentRunThrowsAMissingCall(): void
    {
        try {
            $this->client->verifyAgentRun(['run' => $this->run, 'expectedTools' => [['name' => 'book']]]);
            $this->fail('expected a VerificationException');
        } catch (VerificationException $e) {
            $this->assertStringStartsWith('FAIL: ', $e->getMessage());
            $this->assertSame(json_decode($e->getBody(), true)['text'], $e->getMessage());
            $this->assertStringContainsString('MISSING_CALL', $e->getBody());
        }
    }

    public function testTheOlderChecksAndExplainAnswer(): void
    {
        $toolCall = $this->client->checkToolCall(['provider' => 'OPENAI', 'toolName' => 'search', 'run' => $this->run]);
        $this->assertSame([true, 'PASS'], [$toolCall->passed, $toolCall->result]);
        $this->assertTrue($this->client->checkCostBudget(['provider' => 'OPENAI', 'maxCostUsd' => 0.05, 'run' => $this->run])->passed);
        $structured = $this->client->checkStructuredOutput(['provider' => 'OPENAI', 'schema' => ['type' => 'object'], 'run' => $this->run]);
        $this->assertContains($structured->status, [202, 406]);
        $summary = $this->client->explainAgentRun(['provider' => 'OPENAI', 'run' => $this->run]);
        $this->assertSame(['search'], $summary['toolCallSequence']);
    }
}
