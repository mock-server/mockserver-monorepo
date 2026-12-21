<?php

declare(strict_types=1);

namespace MockServer\Tests\Unit;

use MockServer\BinaryResponse;
use MockServer\ConnectionOptions;
use MockServer\DnsRecord;
use MockServer\DnsResponse;
use MockServer\Expectation;
use MockServer\GrpcBidiMessage;
use MockServer\GrpcBidiResponse;
use MockServer\GrpcBidiRule;
use MockServer\GrpcStreamMessage;
use MockServer\GrpcStreamResponse;
use MockServer\HttpError;
use MockServer\HttpForward;
use MockServer\HttpForwardValidateAction;
use MockServer\HttpForwardWithFallback;
use MockServer\HttpRequest;
use MockServer\HttpResponse;
use MockServer\HttpSseResponse;
use MockServer\HttpTemplate;
use MockServer\HttpWebSocketResponse;
use MockServer\Jwt;
use MockServer\Llm\Completion;
use MockServer\Llm\ConversationPredicates;
use MockServer\Llm\EmbeddingResponse;
use MockServer\Llm\HttpLlmResponse;
use MockServer\Llm\NormalizationOptions;
use MockServer\Llm\ToolUse;
use MockServer\LoadScenario;
use MockServer\RecoverAfter;
use MockServer\SseEvent;
use MockServer\WebSocketMessage;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * Every nested value the server schema types as an object must reach the wire as {} when it
 * has no fields set; PHP encodes an empty array as [], which the server rejects.
 */
final class EmptyNestedObjectSerialisationTest extends TestCase
{
    /**
     * @return array<string, array{callable(): mixed, string}>
     */
    public static function emptyNestedObjects(): array
    {
        return [
            'forwardWithFallback.httpForward and fallbackResponse' => [
                static fn () => (new HttpForwardWithFallback())->httpForward(new HttpForward())->fallbackResponse(new HttpResponse()),
                '{"httpForward":{},"fallbackResponse":{}}',
            ],
            'recoverAfter.failResponse' => [
                static fn () => RecoverAfter::recoverAfter()->failResponse(new HttpResponse()),
                '{"failResponse":{}}',
            ],
            'httpResponse.connectionOptions and recoverAfter' => [
                static fn () => HttpResponse::response()->connectionOptions(new ConnectionOptions())->recoverAfter(RecoverAfter::recoverAfter()),
                '{"connectionOptions":{},"recoverAfter":{}}',
            ],
            'httpRequest.jwt' => [
                static fn () => HttpRequest::request()->jwt(Jwt::jwt()),
                '{"jwt":{}}',
            ],
            'conditional if/then/else' => [
                static fn () => HttpRequest::conditional(new HttpRequest(), new HttpRequest(), new HttpRequest()),
                '{"if":{},"then":{},"else":{}}',
            ],
            'anyOf branch' => [
                static fn () => HttpRequest::anyOf(new HttpRequest()),
                '{"anyOf":[{}]}',
            ],
            'grpcBidi messages, rules and rule responses' => [
                static fn () => GrpcBidiResponse::response()->message(new GrpcBidiMessage())
                    ->rule((new GrpcBidiRule())->response(new GrpcBidiMessage())),
                '{"messages":[{}],"rules":[{"responses":[{}]}]}',
            ],
            'grpcStream messages' => [
                static fn () => GrpcStreamResponse::response()->message(new GrpcStreamMessage()),
                '{"messages":[{}]}',
            ],
            'sse events' => [
                static fn () => HttpSseResponse::response()->event(SseEvent::event()),
                '{"events":[{}]}',
            ],
            'webSocket messages' => [
                static fn () => HttpWebSocketResponse::response()->message(new WebSocketMessage()),
                '{"messages":[{}]}',
            ],
            'dns records' => [
                static fn () => DnsResponse::response()->answer(DnsRecord::record())->authority(DnsRecord::record())->additional(DnsRecord::record()),
                '{"answerRecords":[{}],"authorityRecords":[{}],"additionalRecords":[{}]}',
            ],
            'template.responseOverride' => [
                static fn () => HttpTemplate::template('VELOCITY', 't')->responseOverride(new HttpResponse()),
                '{"templateType":"VELOCITY","template":"t","responseOverride":{}}',
            ],
            'llm completion and conversationPredicates' => [
                static fn () => HttpLlmResponse::llmResponse()->withCompletion(Completion::completion())
                    ->withConversationPredicates(new ConversationPredicates()),
                '{"completion":{},"conversationPredicates":{}}',
            ],
            'llm embedding' => [
                static fn () => HttpLlmResponse::llmResponse()->withEmbedding(EmbeddingResponse::embedding()),
                '{"embedding":{}}',
            ],
            'llm toolCalls item' => [
                static fn () => Completion::completion()->withToolCall(new ToolUse()),
                '{"toolCalls":[{}]}',
            ],
            'llm normalization' => [
                static fn () => (new ConversationPredicates())->withNormalization(NormalizationOptions::normalization()),
                '{"normalization":{}}',
            ],
            'expectation actions' => [
                static fn () => (new Expectation())->httpRequest(new HttpRequest())->httpResponse(new HttpResponse())
                    ->httpForward(new HttpForward())->httpForwardValidateAction(new HttpForwardValidateAction())
                    ->httpForwardWithFallback(new HttpForwardWithFallback())->httpError(new HttpError())
                    ->httpSseResponse(new HttpSseResponse())->httpWebSocketResponse(new HttpWebSocketResponse())
                    ->grpcStreamResponse(new GrpcStreamResponse())->grpcBidiResponse(new GrpcBidiResponse())
                    ->binaryResponse(new BinaryResponse())->dnsResponse(new DnsResponse())
                    ->httpLlmResponse(new HttpLlmResponse()),
                '{"httpRequest":{},"httpResponse":{},"httpForward":{},"httpForwardValidateAction":{},'
                    . '"httpForwardWithFallback":{},"httpError":{},"httpSseResponse":{},"httpWebSocketResponse":{},'
                    . '"grpcStreamResponse":{},"grpcBidiResponse":{},"binaryResponse":{},"dnsResponse":{},"httpLlmResponse":{}}',
            ],
            'expectation httpResponses item' => [
                static fn () => (new Expectation())->httpResponses(new HttpResponse()),
                '{"httpResponses":[{}]}',
            ],
        ];
    }

    public function testLoadScenarioStepWithAnEmptyRequestWritesAnObject(): void
    {
        $json = json_encode(LoadScenario::scenario('s')->addStep(new HttpRequest())->toArray(), JSON_THROW_ON_ERROR);

        $this->assertStringContainsString('"steps":[{"request":{}}]', $json);
    }

    #[DataProvider('emptyNestedObjects')]
    public function testEmptyNestedObjectIsWrittenAsJsonObject(callable $build, string $expectedJson): void
    {
        $this->assertSame($expectedJson, json_encode($build()->toArray(), JSON_THROW_ON_ERROR));
    }
}
