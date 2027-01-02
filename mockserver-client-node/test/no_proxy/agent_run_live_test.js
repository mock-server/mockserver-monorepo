'use strict';

/*
 * The agent-run checks against a running MockServer (MOCKSERVER_HOST / MOCKSERVER_PORT, as the other live tests):
 * records one OpenAI agent run under a run value of its own, then checks it. Never resets or clears the server.
 */

var { describe, it, before } = require('node:test');
var assert = require('node:assert/strict');
var crypto = require('crypto');
var http = require('http');
var mockServer = require('../../');

var host = process.env.MOCKSERVER_HOST || 'localhost';
var port = parseInt(process.env.MOCKSERVER_PORT, 10) || 1080;
var COMPLETIONS = '/v1/chat/completions';

function post(path, body, headers) {
    return new Promise(function (resolve, reject) {
        var req = http.request({method: 'POST', host: host, port: port, path: path,
            headers: Object.assign({'Content-Type': 'application/json'}, headers)}, function (res) {
            var data = '';
            res.on('data', function (chunk) {
                data += chunk;
            });
            res.on('end', function () {
                resolve({statusCode: res.statusCode, body: data});
            });
        });
        req.on('error', reject);
        req.end(JSON.stringify(body));
    });
}

function completion(number, message, promptTokens) {
    return {
        id: 'chatcmpl-' + number, object: 'chat.completion', created: number, model: 'gpt-4o',
        choices: [{index: 0, message: message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop'}],
        usage: {prompt_tokens: promptTokens, completion_tokens: 50, total_tokens: promptTokens + 50}
    };
}

describe('agent-run checks against a live MockServer', function () {
    var client = mockServer.mockServerClient(host, port);
    var runValue = 'node-' + crypto.randomUUID();
    var run = {source: 'header', name: 'x-eval-run', value: runValue};

    before(async function () {
        var replies = [
            {role: 'assistant', content: null, tool_calls: [{id: 'call_1', type: 'function',
                function: {name: 'search', arguments: JSON.stringify({city: 'Paris'})}}]},
            {role: 'assistant', content: JSON.stringify({hotel: 'Ritz'})}
        ];
        await client.mockAnyResponse(replies.map(function (reply, turn) {
            return {
                priority: 100 - turn,
                times: {remainingTimes: 1},
                httpRequest: {method: 'POST', path: COMPLETIONS, headers: {'x-eval-run': [runValue]}},
                httpResponse: {headers: {'content-type': ['application/json']},
                    body: JSON.stringify(completion(turn + 1, reply, 1000 + 100 * turn))}
            };
        }));
        var question = {role: 'user', content: 'Book a hotel in Paris'};
        var first = await post(COMPLETIONS, {model: 'gpt-4o', messages: [question]}, {'x-eval-run': runValue});
        assert.equal(first.statusCode, 200);
        var second = await post(COMPLETIONS, {model: 'gpt-4o', messages: [question, replies[0],
            {role: 'tool', tool_call_id: 'call_1', content: 'Ritz, 300 EUR'}]}, {'x-eval-run': runValue});
        assert.equal(second.statusCode, 200);
    });

    it('verifyAgentRun passes when the run called search', async function () {
        var result = await client.verifyAgentRun({run: run, expectedTools: [{name: 'search'}]});
        assert.equal(result.statusCode, 202);
        assert.equal(result.passed, true);
        assert.equal(result.body.result, 'PASS');
        assert.equal(result.result, 'PASS');
        assert.ok(result.text.startsWith('PASS: '), result.text);
    });

    it('checkAgentRun reports a missing call without rejecting', async function () {
        var result = await client.checkAgentRun({run: run, expectedTools: [{name: 'book'}]});
        assert.equal(result.statusCode, 406);
        assert.equal(result.passed, false);
        assert.ok(result.body.problems.some(function (problem) {
            return problem.kind === 'MISSING_CALL';
        }), JSON.stringify(result.body));
    });

    it('verifyAgentRun rejects a missing call as a failed verification', async function () {
        await assert.rejects(Promise.resolve(client.verifyAgentRun({run: run, expectedTools: [{name: 'book'}]})), function (error) {
            assert.ok(error instanceof mockServer.MockServerError);
            assert.equal(error.status, 406);
            assert.equal(error.message, JSON.parse(error.body).text);
            assert.ok(error.message.startsWith('FAIL: '), error.message);
            assert.match(error.body, /MISSING_CALL/);
            return true;
        });
    });

    it('the older checks and explainAgentRun answer for the run', async function () {
        var toolCall = await client.checkToolCall({provider: 'OPENAI', toolName: 'search', run: run});
        assert.equal(toolCall.passed, true, JSON.stringify(toolCall.body));
        assert.equal(toolCall.result, 'PASS');
        var cost = await client.checkCostBudget({provider: 'OPENAI', maxCostUsd: 0.05, run: run});
        assert.equal(cost.passed, true, JSON.stringify(cost.body));
        var structured = await client.checkStructuredOutput({provider: 'OPENAI', schema: {type: 'object'}, run: run});
        assert.equal(structured.statusCode, 202, JSON.stringify(structured.body));
        assert.equal(structured.passed, true);
        var summary = await client.explainAgentRun({provider: 'OPENAI', run: run});
        assert.deepEqual(summary.toolCallSequence, ['search']);
    });
});
