'use strict';

/*
 * Every case in test-fixtures/errors, answered as a 10.x server answers it (JSON, because the client asks for it)
 * and as an older server does (text), rejects with a MockServerError carrying the server's own words.
 */

var { describe, it, before, after } = require('node:test');
var assert = require('node:assert/strict');
var fs = require('fs');
var http = require('http');
var net = require('net');
var path = require('path');
var mockServer = require('../../');

var FIXTURES = path.resolve(__dirname, '../../../test-fixtures/errors');

var fixtures = fs.readdirSync(FIXTURES).filter(function (name) {
    return name.endsWith('.json');
}).sort().map(function (name) {
    return JSON.parse(fs.readFileSync(path.join(FIXTURES, name), 'utf8'));
});

function rejectionOf(promise) {
    return Promise.resolve(promise).then(function (value) {
        throw new Error('expected a rejection, got ' + JSON.stringify(value));
    }, function (reason) {
        return reason;
    });
}

function operation(fixture) {
    if (typeof fixture.operation === 'string') {
        return fixture.operation;
    }
    return fixture.request.method + ' ' + fixture.request.path.split('?')[0];
}

// the operations this test has a real client call for; every other case goes through the same transport and error
// factory by reset(), because the test server answers any request with the fixture's answer
function callFor(client, fixture) {
    switch (operation(fixture)) {
        case 'PUT /mockserver/expectation':
            return client.mockAnyResponse({httpRequest: {path: '/orders'}, httpResponse: {statusCode: 200}});
        case 'PUT /mockserver/verify':
            return client.verify({method: 'GET', path: '/orders'}, 1);
        case 'PUT /mockserver/verifySequence':
            return client.verifySequence({path: '/login'}, {path: '/orders'});
        default:
            return client.reset();
    }
}

describe('server errors from the shared fixtures', function () {
    var server;
    var port;
    var answer;
    var requests = [];

    before(function () {
        server = http.createServer(function (req, res) {
            req.resume();
            req.on('end', function () {
                requests.push({url: req.url, accept: req.headers.accept});
                res.writeHead(answer.status, {'Content-Type': answer.contentType});
                res.end(answer.body);
            });
        });
        return new Promise(function (resolve) {
            server.listen(0, '127.0.0.1', function () {
                port = server.address().port;
                resolve();
            });
        });
    });

    after(function () {
        return new Promise(function (resolve) {
            server.close(resolve);
        });
    });

    fixtures.forEach(function (fixture) {
        it('rejects with the JSON error for ' + fixture.description, async function () {
            var body = JSON.stringify(fixture.response.json);
            answer = {status: fixture.response.status, contentType: 'application/json; charset=utf-8', body: body};
            var client = mockServer.mockServerClient('127.0.0.1', port);

            var error = await rejectionOf(callFor(client, fixture));

            assert.equal(requests[requests.length - 1].accept, 'application/json');
            assert.ok(error instanceof mockServer.MockServerError, String(error));
            assert.equal(error.message, fixture.response.json.text);
            assert.equal(String(error), fixture.response.json.text);
            assert.equal(error.status, fixture.response.status);
            assert.equal(error.statusCode, fixture.response.status);
            assert.equal(error.kind, fixture.response.json.kind);
            assert.equal(error.fix, fixture.response.json.fix === undefined ? null : fixture.response.json.fix);
            assert.equal(error.body, body);
            assert.deepEqual(JSON.parse(error.body), fixture.response.json);
            assert.deepEqual(error.problems, fixture.response.json.problems || []);
        });

        it('rejects with the text error, as sent, for ' + fixture.description + ' from an older server', async function () {
            answer = {status: fixture.response.status, contentType: fixture.response.contentTypeWithoutAccept, body: fixture.response.text};
            var client = mockServer.mockServerClient('127.0.0.1', port);

            var error = await rejectionOf(callFor(client, fixture));

            assert.ok(error instanceof mockServer.MockServerError, String(error));
            assert.equal(error.message, fixture.response.text);
            assert.equal(error.status, fixture.response.status);
            assert.equal(error.kind, null);
            assert.deepEqual(error.problems, []);
            assert.equal(error.fix, null);
            assert.equal(error.body, fixture.response.text);
        });
    });

    it('names the status when an error has no body', async function () {
        answer = {status: 404, contentType: 'text/plain', body: ''};
        var client = mockServer.mockServerClient('127.0.0.1', port);

        var error = await rejectionOf(client.verify({path: '/orders'}, 1));

        assert.equal(error.message, 'HTTP 404');
        assert.equal(error.status, 404);
        assert.equal(error.body, '');
    });

    it('passes a verification only on a 202', async function () {
        var client = mockServer.mockServerClient('127.0.0.1', port);
        answer = {status: 202, contentType: 'text/plain', body: ''};
        await client.verify({path: '/orders'}, 1);
        await client.verifySequence({path: '/login'}, {path: '/orders'});

        answer = {status: 200, contentType: 'text/plain', body: ''};
        var verifyError = await rejectionOf(client.verify({path: '/orders'}, 1));
        var sequenceError = await rejectionOf(client.verifySequence({path: '/login'}, {path: '/orders'}));

        [verifyError, sequenceError].forEach(function (error) {
            assert.ok(error instanceof mockServer.MockServerError, 'got ' + error);
            assert.equal(error.status, 200);
            assert.equal(error.message, 'HTTP 200');
        });
    });

    it('calls the error callback for a verification answered with a 200', async function () {
        answer = {status: 200, contentType: 'text/plain', body: 'not MockServer'};
        var client = mockServer.mockServerClient('127.0.0.1', port);

        var error = await new Promise(function (resolve, reject) {
            client.verify({path: '/orders'}, 1).then(function () {
                reject(new Error('should not pass'));
            }, resolve);
        });

        assert.equal(error.status, 200);
        assert.equal(error.message, 'not MockServer');
    });

    it('keeps at most 1 MiB of an error body and of its message', async function () {
        var max = 1024 * 1024;
        var client = mockServer.mockServerClient('127.0.0.1', port);
        answer = {status: 500, contentType: 'text/plain', body: 'x'.repeat(max + 10)};

        var cut = await rejectionOf(client.verify({path: '/orders'}, 1));

        assert.equal(cut.message, 'x'.repeat(max) + '\n[truncated by the client]');
        assert.equal(cut.body, 'x'.repeat(max) + '\n[truncated by the client]');

        answer = {status: 500, contentType: 'text/plain', body: 'x'.repeat(max)};
        var kept = await rejectionOf(client.verify({path: '/orders'}, 1));

        assert.equal(kept.message, 'x'.repeat(max));
        assert.equal(kept.body, 'x'.repeat(max));

        var pair = new mockServer.MockServerError('x'.repeat(max - 1) + '\uD83D\uDE00', 500, '');
        assert.equal(pair.message, 'x'.repeat(max - 1) + '\n[truncated by the client]');
    });

    it('keeps a connection failure apart from a server error', async function () {
        var freePort = await new Promise(function (resolve) {
            var probe = net.createServer();
            probe.listen(0, '127.0.0.1', function () {
                var free = probe.address().port;
                probe.close(function () {
                    resolve(free);
                });
            });
        });
        var client = mockServer.mockServerClient('127.0.0.1', freePort);

        var error = await rejectionOf(client.verify({path: '/orders'}, 1));

        assert.equal(error instanceof mockServer.MockServerError, false);
        assert.equal(error, "Can't connect to MockServer running on host: \"127.0.0.1\" and port: \"" + freePort + "\"");
    });
});
