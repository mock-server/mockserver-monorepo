'use strict';

/*
 * Every case in test-fixtures/agent-runs, answered by a local server standing in for MockServer: the client sends
 * the check as given, check* settles a 202 and a 406 alike, verify* rejects a 406 as a failed verification in the
 * server's words, and any other answer rejects as the server's error.
 */

var { describe, it, before, after } = require('node:test');
var assert = require('node:assert/strict');
var fs = require('fs');
var http = require('http');
var path = require('path');
var mockServer = require('../../');

var FIXTURES = path.resolve(__dirname, '../../../test-fixtures/agent-runs');

var fixtures = fs.readdirSync(FIXTURES).filter(function (name) {
    return name.endsWith('.json');
}).sort().map(function (name) {
    return {name: name, fixture: JSON.parse(fs.readFileSync(path.join(FIXTURES, name), 'utf8'))};
});

var EMPTY_AND_ZERO = JSON.parse(fs.readFileSync(path.join(FIXTURES, 'requests', 'empty-and-zero-values.json'), 'utf8')).cases;

var METHODS = {
    verifyAgentRun: {verify: 'verifyAgentRun', check: 'checkAgentRun'},
    verifyToolCall: {verify: 'verifyToolCall', check: 'checkToolCall'},
    verifyCostBudget: {verify: 'verifyCostBudget', check: 'checkCostBudget'},
    verifyStructuredOutput: {verify: 'verifyStructuredOutput', check: 'checkStructuredOutput'}
};

function endpoint(fixture) {
    return fixture.request.path.substring('/mockserver/llm/'.length);
}

function outcomeOf(thenable) {
    return Promise.resolve(thenable).then(function (value) {
        return {resolved: value};
    }, function (reason) {
        return {rejected: reason};
    });
}

// a failed check's message: the verdict's text, else the whole raw body
function verdictText(json, raw) {
    return typeof json.text === 'string' ? json.text : raw;
}

// the server's text: JSON text, else message, else error, else the raw body
function serverText(json, raw) {
    var field = ['text', 'message', 'error'].filter(function (name) {
        return typeof json[name] === 'string';
    })[0];
    return field ? json[field] : raw;
}

describe('agent-run checks from the shared fixtures', function () {
    var server;
    var client;
    var answer;
    var requests = [];

    before(function () {
        server = http.createServer(function (req, res) {
            var body = '';
            req.on('data', function (chunk) {
                body += chunk;
            });
            req.on('end', function () {
                requests.push({method: req.method, url: req.url, body: body, accept: req.headers.accept});
                res.writeHead(answer.status, {'Content-Type': 'application/json', 'Connection': 'close'});
                res.end(answer.body);
            });
        });
        return new Promise(function (resolve) {
            server.listen(0, '127.0.0.1', function () {
                client = mockServer.mockServerClient('127.0.0.1', server.address().port);
                resolve();
            });
        });
    });

    after(function () {
        return new Promise(function (resolve) {
            server.close(resolve);
        });
    });

    async function send(fixture, method) {
        answer = {status: fixture.response.status, body: JSON.stringify(fixture.response.json)};
        requests.length = 0;
        var outcome = await outcomeOf(client[method](fixture.request.body));
        assert.equal(requests.length, 1);
        assert.equal(requests[0].method, fixture.request.method);
        assert.equal(requests[0].url, fixture.request.path);
        assert.equal(requests[0].accept, 'application/json');
        assert.deepEqual(JSON.parse(requests[0].body), fixture.request.body);
        return outcome;
    }

    it('reads every fixture', function () {
        assert.ok(fixtures.length >= 14, 'found ' + fixtures.length + ' fixtures');
    });

    fixtures.forEach(function (entry) {
        var fixture = entry.fixture;
        var status = fixture.response.status;
        var json = fixture.response.json;
        var raw = JSON.stringify(json);
        var methods = METHODS[endpoint(fixture)];

        if (!methods) {
            it(entry.name + ': explainAgentRun resolves with the summary', async function () {
                assert.equal(endpoint(fixture), 'explainAgentRun');
                var outcome = await send(fixture, 'explainAgentRun');
                assert.deepEqual(outcome, {resolved: json});
            });
            return;
        }

        it(entry.name + ': ' + methods.check + ' sends the check as given and settles on the answer', async function () {
            var outcome = await send(fixture, methods.check);
            if (status === 202 || status === 406) {
                assert.ok(outcome.resolved, 'expected to resolve, got ' + String(outcome.rejected));
                assert.equal(outcome.resolved.statusCode, status);
                assert.equal(outcome.resolved.passed, status === 202);
                assert.deepEqual(outcome.resolved.body, json);
                assert.equal(outcome.resolved.result, json.result);
                assert.equal(outcome.resolved.summary, json.summary);
                assert.equal(outcome.resolved.text, json.text);
                assert.deepEqual(outcome.resolved.problems, json.problems);
                if (json.problems.length) {
                    assert.equal(outcome.resolved.problems[0].kind, json.problems[0].kind);
                }
            } else {
                assert.ok(outcome.rejected instanceof mockServer.MockServerError);
                assert.equal(outcome.rejected.status, status);
                assert.equal(outcome.rejected.message, serverText(json, raw));
            }
        });

        it(entry.name + ': ' + methods.verify + ' resolves a pass and rejects anything else', async function () {
            var outcome = await send(fixture, methods.verify);
            if (status === 202) {
                assert.deepEqual(outcome, {resolved: {statusCode: 202, passed: true, result: 'PASS', summary: json.summary,
                    text: json.text, problems: [], body: json}});
                return;
            }
            assert.ok(outcome.rejected instanceof mockServer.MockServerError, 'expected a MockServerError, got ' + JSON.stringify(outcome));
            assert.equal(outcome.rejected.status, status);
            assert.equal(outcome.rejected.body, raw);
            assert.equal(outcome.rejected.message, status === 406 ? verdictText(json, raw) : serverText(json, raw));
        });
    });

    function named(name) {
        return fixtures.filter(function (entry) {
            return entry.name === name;
        })[0].fixture;
    }

    it('verifyAgentRun-inconclusive: verifyAgentRun rejects with the verdict\'s text, which says INCONCLUSIVE', async function () {
        var fixture = named('verifyAgentRun-inconclusive.json');
        var outcome = await send(fixture, 'verifyAgentRun');
        assert.equal(outcome.rejected.status, 406);
        assert.equal(outcome.rejected.message, fixture.response.json.text);
        assert.ok(outcome.rejected.message.startsWith('INCONCLUSIVE: '), outcome.rejected.message);
        assert.equal(outcome.rejected.body, JSON.stringify(fixture.response.json));
    });

    it('verifyCostBudget-inconclusive: verify rejects with INCONCLUSIVE, check returns it as not passed', async function () {
        var fixture = named('verifyCostBudget-inconclusive.json');
        var verified = await send(fixture, 'verifyCostBudget');
        assert.ok(verified.rejected instanceof mockServer.MockServerError);
        assert.equal(verified.rejected.status, 406);
        assert.ok(verified.rejected.message.startsWith('INCONCLUSIVE:'), verified.rejected.message);
        assert.equal(verified.rejected.body, JSON.stringify(fixture.response.json));
        assert.equal(verified.rejected.problems[0].kind, 'INCOMPLETE_EVIDENCE');
        var checked = await send(fixture, 'checkCostBudget');
        assert.equal(checked.resolved.result, 'INCONCLUSIVE');
        assert.equal(checked.resolved.passed, false);
        assert.equal(checked.resolved.problems[0].hint, fixture.response.json.problems[0].hint);
        assert.equal(checked.resolved.body.withinBudget, true);
    });

    it('verifyToolCall-fail: verifyToolCall rejects with the verdict\'s text, not the older message field', async function () {
        var fixture = named('verifyToolCall-fail.json');
        var outcome = await send(fixture, 'verifyToolCall');
        assert.equal(outcome.rejected.message, fixture.response.json.text);
        assert.ok(outcome.rejected.message.startsWith('FAIL: cancel was not called\n- '), outcome.rejected.message);
    });

    it('a 406 with no text rejects verify with the whole body, not its message field', async function () {
        var raw = JSON.stringify({result: 'FAIL', passed: false, message: 'older wording'});
        answer = {status: 406, body: raw};
        var outcome = await outcomeOf(client.verifyToolCall({toolName: 'cancel'}));
        assert.ok(outcome.rejected instanceof mockServer.MockServerError);
        assert.equal(outcome.rejected.status, 406);
        assert.equal(outcome.rejected.message, raw);
        assert.equal(outcome.rejected.body, raw);
    });

    it('an empty 406 rejects verify as HTTP 406', async function () {
        answer = {status: 406, body: ''};
        var outcome = await outcomeOf(client.verifyAgentRun({}));
        assert.equal(outcome.rejected.status, 406);
        assert.equal(outcome.rejected.message, 'HTTP 406');
    });

    it('verifyAgentRun-partial-run: both forms reject with the server\'s 400', async function () {
        var fixture = named('verifyAgentRun-partial-run.json');
        for (var method of ['verifyAgentRun', 'checkAgentRun']) {
            var outcome = await send(fixture, method);
            assert.ok(outcome.rejected instanceof mockServer.MockServerError);
            assert.equal(outcome.rejected.status, 400);
            assert.equal(outcome.rejected.message, fixture.response.json.text);
            assert.equal(outcome.rejected.kind, 'INVALID_REQUEST');
        }
    });

    it('verifyAgentRun-newer-server: decodes a verdict and problem kind this client does not know, not passed', async function () {
        var fixture = named('verifyAgentRun-newer-server.json');
        var outcome = await send(fixture, 'checkAgentRun');
        var verdict = outcome.resolved.body;
        assert.equal(outcome.resolved.passed, false);
        assert.equal(outcome.resolved.result, 'PARTIAL');
        assert.ok(outcome.resolved.text.startsWith('PARTIAL: '), outcome.resolved.text);
        assert.equal(verdict.result, 'PARTIAL');
        assert.equal(verdict.problems[1].kind, 'LOOPED_TOOL');
        assert.equal(verdict.problems[0].severity, 'HIGH');
        assert.equal(verdict.observed.retries, 1);
        assert.equal(verdict.confidence, 0.4);
    });

    it('a 200 to a check is not a pass: it rejects with status 200', async function () {
        answer = {status: 200, body: ''};
        for (var method of ['verifyAgentRun', 'checkAgentRun']) {
            var outcome = await outcomeOf(client[method]({run: {source: 'header', name: 'x-eval-run', value: 'r'}}));
            assert.ok(outcome.rejected instanceof mockServer.MockServerError);
            assert.equal(outcome.rejected.status, 200);
            assert.equal(outcome.rejected.message, 'HTTP 200');
        }
    });

    EMPTY_AND_ZERO.forEach(function (testCase) {
        it('requests/empty-and-zero-values ' + testCase.name + ': sends every empty and zero value as written', async function () {
            var explain = testCase.check === 'explainAgentRun';
            answer = explain ? {status: 200, body: '{}'} : {status: 202, body: JSON.stringify({result: 'PASS', passed: true, problems: []})};
            requests.length = 0;
            var method = explain ? 'explainAgentRun' : METHODS[testCase.check].check;
            var outcome = await outcomeOf(client[method](JSON.parse(JSON.stringify(testCase.body))));
            assert.ok(outcome.resolved, 'expected to resolve, got ' + String(outcome.rejected));
            assert.equal(requests.length, 1);
            assert.equal(requests[0].url, '/mockserver/llm/' + testCase.check);
            assert.deepEqual(JSON.parse(requests[0].body), testCase.body);
        });
    });

    it('a 406 whose body is not JSON rejects checkAgentRun with the body', async function () {
        answer = {status: 406, body: 'not a verdict'};
        var outcome = await outcomeOf(client.checkAgentRun({}));
        assert.equal(outcome.rejected.status, 406);
        assert.equal(outcome.rejected.message, 'not a verdict');
    });
});
