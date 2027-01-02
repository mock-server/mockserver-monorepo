# MockServer PHP Client

PHP client for [MockServer](https://www.mock-server.com) - enables easy mocking of any system you integrate with via HTTP or HTTPS.

## Requirements

- PHP 8.1+
- Composer

## Installation

```bash
composer require mock-server/mockserver-client
```

## Quick Start

```php
<?php

use MockServer\MockServerClient;
use MockServer\HttpRequest;
use MockServer\HttpResponse;
use MockServer\VerificationTimes;

// Connect to MockServer
$client = new MockServerClient('localhost', 1080);

// Create an expectation
$client->when(
    HttpRequest::request()->method('GET')->path('/hello')
)->respond(
    HttpResponse::response()
        ->statusCode(200)
        ->header('Content-Type', 'application/json')
        ->body('{"message":"world"}')
);

// Verify the request was received
$client->verify(
    HttpRequest::request()->path('/hello'),
    VerificationTimes::atLeast(1)
);

// Reset all expectations
$client->reset();
```

When MockServer accepts control-plane Basic authentication, call `withControlPlaneBasicAuthentication($username, $password)` on a secure client (MockServer refuses Basic credentials without TLS). A bearer token, when also set, is sent instead.

```php
$client = (new MockServerClient('localhost', 1080, secure: true))
    ->withControlPlaneBasicAuthentication('admin', getenv('MOCKSERVER_PASSWORD'));
```

## API

### Creating Expectations

```php
use MockServer\Times;
use MockServer\TimeToLive;
use MockServer\Delay;
use MockServer\HttpForward;

// Respond with a delay
$client->when(
    HttpRequest::request()->method('POST')->path('/api/data')
        ->header('Content-Type', 'application/json')
        ->jsonBody(['key' => 'value'])
)->respond(
    HttpResponse::response()
        ->statusCode(201)
        ->body('{"id": 1}')
        ->delay(Delay::milliseconds(500))
);

// Match only 3 times, with priority
$client->when(
    HttpRequest::request()->path('/limited'),
    Times::exactly(3),
    TimeToLive::exactly('SECONDS', 60),
    priority: 10
)->respond(
    HttpResponse::response()->statusCode(200)
);

// Forward to another server
$client->when(
    HttpRequest::request()->path('/proxy')
)->forward(
    HttpForward::forward()->host('backend.local')->port(8080)->scheme('HTTP')
);
```

### JWT Request Matcher

Match a request by inspecting a JSON Web Token carried on it (by default the
`authorization` header with a `Bearer` scheme). Each claim is matched by exact
string or regular expression; a leading `!` negates the match for that claim.

```php
use MockServer\Jwt;

$client->when(
    HttpRequest::request()->method('GET')->path('/secure')
        ->jwt(
            Jwt::jwt()
                ->claim('sub', 'user-123')          // exact match
                ->claim('role', '!admin')           // negated match
                ->claim('email', '^.+@example.com$') // regex match
                ->issuer('https://issuer.example.com')
                ->audience('my-api')
                ->algorithm('RS256')
                ->header('authorization')            // optional (default: authorization)
                ->scheme('Bearer')                   // optional
        )
)->respond(
    HttpResponse::response()->statusCode(200)
);
```

### Client IP Matcher

Match requests by the client IP address or CIDR range, IPv4 or IPv6. The client address is the TCP peer of the connection, not `X-Forwarded-For`; prefix with `!` to match every other address.

```php
$client->when(
    HttpRequest::request()->path('/internal')->clientIp('10.0.0.0/8')
)->respond(
    HttpResponse::response()->statusCode(200)
);
```

### Any-of (logical OR) Matcher

`HttpRequest::anyOf(...)` matches a request when any one of its branches does, tried in order; `->not()` matches requests that match none of them. A branch may be an OpenAPI matcher, a conditional or another anyOf. `ExplainedExpectation::$anyOf` says which branch came closest when none matches.

```php
$client->when(
    HttpRequest::anyOf(
        HttpRequest::request()->method('GET')->path('/pets'),
        HttpRequest::request()->method('GET')->path('/animals')
    )
)->respond(
    HttpResponse::response()->body('pets or animals')
);
```

### ALL_OF Body Matcher

Require several body matchers to all match the same request body. Compose any
typed body matcher arrays — `HttpRequest::jsonPathBody()` and
`HttpRequest::regexBody()` are provided as convenient helpers.

```php
$client->when(
    HttpRequest::request()->method('POST')->path('/api/data')
        ->allOfBody([
            HttpRequest::jsonPathBody('$.name'),
            HttpRequest::regexBody('.*active.*'),
        ])
)->respond(
    HttpResponse::response()->statusCode(200)
);
```

### Date-Time Value Matchers

A header, query string parameter, path parameter or cookie value can be a
`DateTimeMatcher` instead of a plain string, added with `headerMatcher()`,
`queryStringParameterMatcher()`, `cookieMatcher()` or `pathParameter()`
(which takes strings or matchers). The request value must be a
date-time before, after or equal to the expected one. The expected value is
`now`, `now <offset>` (for example `now -1 hours`) or an ISO-8601, RFC-1123 or
epoch date-time. Options are `withActualFormat()`, `withTruncateExpected()`,
`withTruncateActual()`, `withApplyTruncationLast()`, `withZone()` and
`withNot()`; each returns a new matcher. A plain string such as
`'before:2026-01-01'` is still matched literally.

```php
use MockServer\DateTimeMatcher;

$client->when(
    HttpRequest::request()->method('GET')->path('/reports')
        ->headerMatcher('X-Issued-At', DateTimeMatcher::after('now -1 hours'))
        ->headerMatcher('If-Modified-Since', DateTimeMatcher::before('2026-10-21T00:00:00Z')->withActualFormat('rfc1123'))
        ->queryStringParameterMatcher('from', DateTimeMatcher::after('2026-01-01')->withActualFormat('dd/MM/yyyy'))
        ->cookieMatcher('seen', DateTimeMatcher::equalToDateTime('now')->withTruncateExpected('startOfDay')->withTruncateActual('startOfDay'))
)->respond(
    HttpResponse::response()->statusCode(200)
);
```

A JSON_PATH or XPATH body can compare the value it selects as a date-time; the
body matches when any selected value (or node text) satisfies it:

```php
HttpRequest::request()->path('/orders')
    ->matcherBody(HttpRequest::jsonPathBody('$.order.created', DateTimeMatcher::after('now -1 days')));
```

### Conditional and OpenAPI Request Matchers

`HttpRequest::conditional($if, $then, $else)` builds an if/then/else matcher,
written as an `httpRequest` holding `if`, `then` and `else`: when `$if` matches,
`$then` must match too, otherwise `$else` must (with no else, it matches
whenever `$if` does not). Each branch is an `HttpRequest`, including an OpenAPI
matcher (`HttpRequest::openAPI($specUrlOrPayload, $operationId)`) or another
conditional; `->not()` inverts any matcher. `HttpRequest::fromArray()` reads
these back, and `Expectation::fromArray()` exposes the typed request through
`getHttpRequest()`. These need a client released after 8.0.0. <!-- version-ref:keep -->

```php
$client->when(
    HttpRequest::conditional(
        HttpRequest::request()->method('POST')->header('content-type', 'application/json'),
        HttpRequest::request()->jsonSchemaBody('{"type": "object", "required": ["orderId"]}'),
        HttpRequest::request()->method('GET')
    )
)->respond(
    HttpResponse::response()->statusCode(200)
);
```

### Class Callbacks

A **class callback** references a server-side class (already on MockServer's
classpath) that implements one of MockServer's callback interfaces, and lets
MockServer compute the response — or the request to forward — dynamically. It is
pure JSON over the control plane, so it works fully from the PHP client.

```php
use MockServer\Expectation;
use MockServer\HttpClassCallback;
use MockServer\Delay;

// Respond using a server-side ExpectationResponseCallback class
$client->upsertExpectation(
    (new Expectation())
        ->httpRequest(HttpRequest::request()->method('GET')->path('/dynamic'))
        ->httpResponseClassCallback('com.example.MyResponseCallback')
);

// Optionally add a delay / mark the connection primary
$client->upsertExpectation(
    (new Expectation())
        ->httpRequest(HttpRequest::request()->path('/delayed'))
        ->httpResponseClassCallback(
            HttpClassCallback::callback('com.example.MyResponseCallback')
                ->delay(Delay::milliseconds(250))
                ->primary(true)
        )
);

// Forward using a server-side ExpectationForwardCallback class
$client->upsertExpectation(
    (new Expectation())
        ->httpRequest(HttpRequest::request()->path('/proxy'))
        ->httpForwardClassCallback('com.example.MyForwardCallback')
);
```

> **Object / closure callbacks are not available in PHP.** MockServer also
> supports *object* (closure) callbacks, where the callback runs in your own
> process: the client opens a callback **WebSocket**, the server hands it a
> `clientId`, and on each match it streams the request to your code, which
> returns the response. The PHP client is **REST-only and does not implement
> that callback WebSocket**, so object/closure callbacks cannot be used from
> PHP — use a **class callback** (a class on the MockServer classpath) instead.
> This is a transport limitation of the PHP client, not of MockServer.

See [`examples/php/callback`](../examples/php/callback) for a runnable example.

### Verification

```php
use MockServer\VerificationTimes;

// Verify at least once
$client->verify(
    HttpRequest::request()->path('/hello'),
    VerificationTimes::atLeast(1)
);

// With no times, the server checks at least once
$client->verify(HttpRequest::request()->path('/hello'));

// Verify exactly 3 times
$client->verify(
    HttpRequest::request()->method('POST')->path('/api'),
    VerificationTimes::exactly(3)
);

// Verify sequence
$client->verifySequence(
    HttpRequest::request()->path('/first'),
    HttpRequest::request()->path('/second')
);
```

A failed verification raises `VerificationException`, whose message is
MockServer's whole report.

### Agent Runs

Check an AI agent's run, recorded as MockServer mocked its model calls: the tools it called, their order and
arguments, how many calls and what they cost. Needs MockServer 10.0.0 or later. The check is sent as given, and <!-- version-ref:keep -->
MockServer applies its defaults.

```php
$run = ['source' => 'header', 'name' => 'x-eval-run', 'value' => 'paris-3'];

// Returns an AgentCheckResult on a pass; a run that did not pass throws VerificationException.
$result = $client->verifyAgentRun(['run' => $run, 'expectedTools' => [['name' => 'search']]]);

// checkAgentRun returns the result whether the run passed or not, for a pass rate:
// $status, $passed, $result, $summary, $text, $problems and the whole $body.
$passed = 0;
foreach (['run-1', 'run-2', 'run-3'] as $value) {
    $result = $client->checkAgentRun([
        'run' => ['source' => 'header', 'name' => 'x-eval-run', 'value' => $value],
        'expectedTools' => [['name' => 'search']],
    ]);
    $passed += $result->passed ? 1 : 0;
}
echo "pass rate {$passed}/3\n";
```

A `VerificationException`'s message is MockServer's `text` for the verdict, such as
`FAIL: book was called before search` followed by one line per problem with its fix; `getBody()` is the verdict's
JSON as sent. An `INCONCLUSIVE` verdict is not a pass: MockServer could not tell, for example because no price is
known for the model, and the message starts `INCONCLUSIVE:`. `verifyToolCall`, `verifyCostBudget` and
`verifyStructuredOutput` (each with a `check*` form) and `explainAgentRun` work the same way. See
[AI agent evals](https://www.mock-server.com/mock_server/ai_agent_evals.html).

Empty and zero values are sent as written, so leave a key out to get MockServer's default. For example,
`'order' => 'STRICT'` with `'expectedTools' => []` means the run must make no tool calls, and `'maxToolCalls' => 0`
allows none. A PHP array inside the check is sent as JSON as it is, so an empty one is `[]`: use `new \stdClass()`
for an empty JSON object, such as `'arguments' => new \stdClass()` or `'schema' => new \stdClass()`. `path` matches a
model call's path exactly or as a regex.

### Errors

When MockServer answers with an error, the client raises a
`MockServer\Exception\ServerErrorException`. The client asks for MockServer's
error JSON, so the exception says what went wrong and what to do:

| Method | What it returns |
|---|---|
| `getMessage()` | MockServer's own text, unchanged |
| `getStatus()` | the HTTP status, for example `400` or `500` |
| `getKind()` | the error's kind, such as `INVALID_EXPECTATION` |
| `getProblems()` | each problem, with its `location`, `message` and often a `hint` |
| `getFix()` | what to do about it |
| `getBody()` | the response body exactly as sent |

```php
use MockServer\Exception\ServerErrorException;

try {
    $client->when(HttpRequest::request()->path('/orders'))->respond(HttpResponse::response());
} catch (ServerErrorException $e) {
    echo $e->getKind() . PHP_EOL;    // INVALID_EXPECTATION
    echo $e->getMessage() . PHP_EOL; // incorrect expectation json format: ...
}
```

A `400` or `404` is an `InvalidRequestException` and a switched-off feature a
`FeatureNotEnabledException`, both subclasses of `ServerErrorException`. An
older MockServer answers in text: then the message is the body as sent and
`getKind()` is `null`. Match on the kind and status, not on the wording. A
failure to reach MockServer is a `ConnectionException`, and an argument the
client cannot send an `InvalidArgumentException`. See
[the errors page](https://www.mock-server.com/mock_server/errors.html).

Unknown fields are sent as written. `Expectation::fromArray()`,
`HttpRequest::fromArray()` and `LoadCheck::fromArray()` keep every key they do not
model and send it back unchanged, without replacing a key the model writes itself.
So a typo such as `['httpRequest' => ['paht' => '/x']]` reaches MockServer, which
refuses it with a `400` whose problem is at `httpRequest.paht` with the hint
`did you mean "path"?`. The client never checks the fields itself.

### Retrieving Recorded Data

```php
// Retrieve recorded requests
$requests = $client->retrieveRecordedRequests(
    HttpRequest::request()->path('/api')
);

// Retrieve active expectations
$expectations = $client->retrieveActiveExpectations();

// Retrieve log messages
$logs = $client->retrieveLogMessages();

// Send expectations back, for example to copy them to another server: the ...ForResend
// methods return Expectation objects that keep an empty JSON object as {}, whereas the
// arrays above hold [] for it, which the server rejects when sent back
foreach ($client->retrieveActiveExpectationsForResend() as $expectation) {
    $otherClient->upsertExpectation($expectation);
}
```

### Expectation Metadata

```php
use MockServer\ExpectationFilter;
use MockServer\RecordedExpectationsOptions;

// Attach metadata (any JSON values) to an expectation
$client->when(HttpRequest::request()->path('/checkout'))
    ->withMetadata(['owner' => 'team-a', 'ticket' => 4211, 'tags' => ['smoke']])
    ->respond(HttpResponse::response()->statusCode(200));

// Retrieve by metadata, by key only, or the expectations that never matched
$mine = $client->retrieveActiveExpectationsByMetadata('owner', 'team-a');
$tagged = $client->retrieveActiveExpectationsByMetadataKey('ticket');
$unused = $client->retrieveUnmatchedExpectations();

// Combine a JSONPath, unmatched and paging
$page = $client->retrieveActiveExpectationsWithFilter(null, ExpectationFilter::expectationFilter()
    ->withMetadataJsonPath('$.tags[?(@ == \'smoke\')]')
    ->withLimit(10)
    ->withOffset(0));
$recorded = $client->retrieveRecordedExpectationsPage(null, 0, 50);
// Replay changing responses in order, keep only some request headers, move large bodies into files
$shaped = $client->retrieveRecordedExpectationsWithOptions(null, RecordedExpectationsOptions::recordedExpectationsOptions()
    ->withRepeatsAsScenarios()
    ->withCaptureHeaders('X-Tenant')
    ->withExtractBodiesLargerThan(1024));

// Clear only the matching expectations (the event log is kept)
$client->clearByMetadata('owner', 'team-a');
$client->clearByMetadataKey('ticket');
$client->clearUnmatchedExpectations();
```

A blank key or JSONPath, a `null` value (use the key-only method instead), a
clear that selects nothing, paging on clear, and a negative offset or limit
all throw `InvalidArgumentException` before anything is sent.

### Debugging Why a Request Did Not Match

```php
// Which expectation would serve a recorded request now, and why each one ahead of it lost
$explanation = $client->explain($correlationId);
foreach ($explanation->skippedExpectations as $skipped) {
    echo "{$skipped->expectationId} {$skipped->reason}: {$skipped->explanation}\n";
}

// How a request compares, field by field, with every active expectation
$result = $client->debugMismatch(HttpRequest::request()->method('GET')->path('/api/users'));

// The closest expectations for recent unmatched requests, with suggested JSON patches
$unmatched = $client->explainUnmatched(5, true);
```

The results are typed objects in `MockServer\Diagnostics` (`RequestExplanation`,
`MismatchDebugResult`, `UnmatchedExplanation`).

### Control Operations

```php
// Clear specific expectations/logs
$client->clear(HttpRequest::request()->path('/old'));
$client->clear(null, 'EXPECTATIONS');  // type: EXPECTATIONS, LOG, or ALL
$client->clearById('my-expectation-id');

// Reset everything
$client->reset();

// Check server status
$status = $client->status();  // ['ports' => [1080]]

// Bind additional ports
$client->bind(1081, 1082);

// Check if server is running
if ($client->hasStarted()) {
    echo "MockServer is ready";
}
```

### SRE Control Plane

Methods for resilience verification — load generation, fault injection, SLO
verdicts, preemption (cordon/drain) and scheduled chaos experiments. Some are
gated behind a server start-up flag and raise `FeatureNotEnabledException`
(HTTP 403), with MockServer's message naming the flag, until that flag is set.

```php
use MockServer\LoadCheck;
use MockServer\LoadScenario;
use MockServer\LoadProfile;
use MockServer\LoadStage;

// Load generation registry: register scenarios (always allowed), then start
// them (requires loadGenerationEnabled=true). Each scenario is an SLI producer.
$scenario = LoadScenario::scenario('checkout-load')
    ->maxRequests(5000)
    ->profile(LoadProfile::of(
        LoadStage::vuRamp(1, 10, 10000),   // warm up
        LoadStage::vuHold(10, 30000),      // steady state
        LoadStage::pause(5000),            // cool down
    ))
    ->addStep(
        HttpRequest::request()->method('GET')->path('/api/item/$iteration.index'),
        Delay::milliseconds(20),
    );

$client->loadScenario($scenario);            // PUT — register (does not run)
$client->startLoadScenarios('checkout-load');// PUT /start — drive load (name or array)
$client->loadScenarios();                    // GET — list all + state
$client->getLoadScenario('checkout-load');   // GET /{name}
$client->getLoadScenarioForResend('checkout-load'); // definition re-sends unchanged
$client->stopLoadScenarios();                // PUT /stop — stop all (or pass names)
$client->deleteLoadScenario('checkout-load');// DELETE /{name}
$client->clearLoadScenarios();               // DELETE — remove all

// Or register-and-start in one call:
$client->runLoadScenario($scenario);

// Per-step checks (LoadCheck) assert on each response; failures feed the
// CHECK_FAILURE_RATE threshold. LoadCheck::fromArray() reads them back.
$checked = LoadScenario::scenario('checked-scenario')
    ->profile(LoadProfile::of(LoadStage::vuHold(5, 60000)))
    ->addStep(
        HttpRequest::request()->method('GET')->path('/api/orders/123'),
        checks: [
            LoadCheck::status('EQUALS', '200'),
            LoadCheck::header('Content-Type', 'CONTAINS', 'application/json'),
            LoadCheck::bodyJsonPath('$.status', 'EQUALS', 'CONFIRMED'),
        ],
    );

// Service-scoped HTTP chaos for a downstream host (optional TTL dead-man's switch)
$client->setServiceChaos('payments.internal:8443', [
    'errorStatus' => 503,
    'errorProbability' => 0.3,
    'latency' => ['timeUnit' => 'MILLISECONDS', 'value' => 200],
], 60000);

// SLO verdict (requires sloTrackingEnabled=true). FAIL raises VerificationException;
// PASS / INCONCLUSIVE return the verdict array.
$verdict = $client->verifySlo([
    'name' => 'checkout-slo',
    'window' => ['type' => 'LOOKBACK', 'lookbackMillis' => 60000],
    'minimumSampleCount' => 20,
    'objectives' => [
        ['sli' => 'LATENCY_P95', 'comparator' => 'LESS_THAN', 'threshold' => 250.0],
        ['sli' => 'ERROR_RATE', 'comparator' => 'LESS_THAN_OR_EQUAL', 'threshold' => 0.01],
    ],
]);

// Preemption — cordon and drain the server (Kubernetes node drain / spot reclaim)
$client->setPreemption(['mode' => 'both', 'drainMillis' => 10000, 'ttlMillis' => 60000]);
$client->preemptionStatus();   // GET
$client->clearPreemption();    // DELETE — uncordon

// Scheduled multi-stage chaos experiment
$client->startChaosExperiment([
    'name' => 'gradual-degradation',
    'stages' => [
        ['durationMillis' => 10000, 'profiles' => ['api.example.com' => ['errorStatus' => 500, 'errorProbability' => 0.1]]],
        ['durationMillis' => 10000, 'profiles' => ['api.example.com' => ['errorStatus' => 500, 'errorProbability' => 0.5]]],
    ],
]);
```

## Mocking LLM APIs

Fluent builders under the `MockServer\Llm` namespace mock provider-agnostic LLM
completions, embeddings, multi-turn conversations and provider failover. The
wire JSON they produce is identical to the Java, Node and Python clients, so a
mock scripted from PHP behaves the same as one scripted anywhere else.

```php
<?php

use MockServer\Llm\Completion;
use MockServer\Llm\IsolationSource;
use MockServer\Llm\LlmConversationBuilder;
use MockServer\Llm\LlmFailoverBuilder;
use MockServer\Llm\LlmMockBuilder;
use MockServer\Llm\Provider;
use MockServer\Llm\Role;
use MockServer\Llm\Usage;

// Single completion mock
LlmMockBuilder::llmMock('/v1/chat/completions')
    ->withProvider(Provider::OPENAI)
    ->withModel('gpt-4o')
    ->respondingWith(
        Completion::completion()
            ->withText('Hello from a mocked model!')
            ->withStopReason('stop')
            ->withUsage(Usage::usage()->withInputTokens(12)->withOutputTokens(8))
    )
    ->applyTo($client);

// Multi-turn conversation (advances MockServer scenario state per turn),
// isolated per session by a request header
LlmConversationBuilder::conversation()
    ->withPath('/v1/chat/completions')
    ->withProvider(Provider::ANTHROPIC)
    ->isolateBy(IsolationSource::header('x-session-id'))
    ->turn()
        ->whenLatestMessageRole(Role::USER)
        ->respondingWith(Completion::completion()->withText('Hi! How can I help?'))
    ->turn()
        ->respondingWith(Completion::completion()->withText('Goodbye!'))
    ->applyTo($client);

// Provider failover: fail twice, then succeed (consecutive identical failures
// are coalesced; default JSON error bodies are supplied per status code)
LlmFailoverBuilder::llmFailover()
    ->withPath('/v1/chat/completions')
    ->withProvider(Provider::OPENAI)
    ->failWith(429)
    ->failWith(503, 2)
    ->thenRespondWith(Completion::completion()->withText('Recovered'))
    ->applyTo($client);
```

## Mocking MCP Servers

`MockServer\Mcp\McpMockBuilder` emulates a Streamable-HTTP MCP (Model Context
Protocol) server speaking JSON-RPC 2.0. It generates the full set of
expectations — `initialize`, `ping`, `notifications/initialized`, plus
`tools/list` + `tools/call`, `resources/list` + `resources/read` and
`prompts/list` + `prompts/get` for any tools, resources and prompts declared.

```php
<?php

use MockServer\Mcp\McpMockBuilder;
use MockServer\Llm\Role;

McpMockBuilder::mcpMock('/mcp')
    ->withServerName('WeatherServer')
    ->withTool('get_weather')
        ->withDescription('Get the weather for a city')
        ->withInputSchema('{"type":"object","properties":{"city":{"type":"string"}}}')
        ->respondingWith('72F and sunny')
    ->and()
    ->withResource('file:///config.json')
        ->withName('config')
        ->withMimeType('application/json')
        ->withContent('{"debug":true}')
    ->and()
    ->withPrompt('greeting')
        ->withArgument('name', 'Who to greet', true)
        ->respondingWith(Role::ASSISTANT, 'Hello there!')
    ->and()
    ->applyTo($client);
```

Every builder also exposes `build()` to obtain the raw `Expectation`
object(s) without registering them (a single `Expectation` for `llmMock`,
or an array of `Expectation` for conversations, failover and MCP).

## Mocking A2A Agents

`MockServer\A2a\A2aMockBuilder` emulates an A2A (Agent-to-Agent) agent speaking
JSON-RPC 2.0 over HTTP. It generates the agent card (`GET /.well-known/agent.json`
by default) plus the `tasks/send`, `tasks/get` and `tasks/cancel` JSON-RPC
methods, and optionally streaming (SSE) and push-notification delivery. A2A is
purely declarative (request matchers plus templated/literal responses), so it is
fully supported by the REST-only PHP client.

```php
<?php

use MockServer\A2a\A2aMockBuilder;

A2aMockBuilder::a2aMock('/a2a')
    ->withAgentName('WeatherAgent')
    ->withAgentDescription('Provides weather forecasts')
    ->withSkill('forecast')
        ->withName('Forecast')
        ->withDescription('Weather forecasting')
        ->withTag('weather')
        ->withExample('What is the weather in London?')
    ->and()
    ->onTaskSend()
        ->matchingMessage('.*weather.*')
        ->respondingWith('72F and sunny')
    ->and()
    ->withStreaming()                                  // advertise + mock message/stream (SSE)
    ->withPushNotifications('http://localhost:1234/a2a/callback')
    ->applyTo($client);
```

When `withPushNotifications(...)` is set, each `tasks/send` returns the JSON-RPC
task response to the caller **and** POSTs the completed task to the webhook URL,
and the agent card advertises `capabilities.pushNotifications: true`. Custom
`onTaskSend()` handlers are matched by a regular expression against
`params.message.parts[0].text`. Like the MCP builder, `build()` returns the raw
array of `Expectation` objects without registering them.

## Start / Launch MockServer

The PHP client does not include a binary launcher (PHP lacks the native WebSocket and subprocess management required for embedded launch). To start MockServer, use one of the following approaches:

- **Docker:** `docker run -d -p 1080:1080 mockserver/mockserver`
- **Executable JAR:** `java -jar mockserver-netty-no-dependencies-<version>.jar -serverPort 1080`
- **Homebrew:** `brew install mockserver && mockserver -serverPort 1080`
- **Another client's launcher:** The Node, Python, Ruby, Go, .NET, and Rust clients can each download and launch MockServer automatically without Java or Docker.

See the [Running MockServer](https://www.mock-server.com/mock_server/running_mock_server.html) documentation for all available options.

## Building

```bash
composer install
```

## Using in tests (PHPUnit)

`MockServer\Testing\MockServerTestTrait` provides a `MockServerClient` and resets
the server before and after each test, so recorded requests, expectations and
logs never leak between tests. Mix it into your PHPUnit test case and call the
lifecycle helpers from `setUp()` / `tearDown()`:

```php
use MockServer\Testing\MockServerTestTrait;
use PHPUnit\Framework\TestCase;

final class MyTest extends TestCase
{
    use MockServerTestTrait;

    protected function setUp(): void    { $this->setUpMockServer(); }
    protected function tearDown(): void { $this->tearDownMockServer(); }

    public function testSomething(): void
    {
        // $this->mockServer is a reset MockServerClient ready to use
        $this->mockServer->reset();
    }
}
```

The server URL is read from the `MOCKSERVER_URL` environment variable (for
example `http://localhost:1080`); when it is unset the test is skipped.

## Running Tests

Unit tests (no server required):

```bash
vendor/bin/phpunit --testsuite Unit
```

Integration tests (requires a running MockServer):

```bash
MOCKSERVER_URL=http://localhost:1080 vendor/bin/phpunit --testsuite Integration
```

## License

Apache 2.0 - see [LICENSE](../LICENSE.md)
