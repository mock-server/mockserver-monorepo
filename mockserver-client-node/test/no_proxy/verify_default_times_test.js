'use strict';

// The times each verify method sends, against a local HTTP server standing in
// for MockServer. With no count, times is left out so the server's default (at
// least once) applies; an explicit count is sent as given.

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var http = require('http');
var mockServerClient = require('../../').mockServerClient;

function startStubServer() {
    return new Promise(function (resolve) {
        var received = [];
        var server = http.createServer(function (req, res) {
            var data = '';
            req.on('data', function (chunk) {
                data += chunk;
            });
            req.on('end', function () {
                received.push(data);
                res.writeHead(202, {'Connection': 'close'});
                res.end();
            });
        });
        server.listen(0, '127.0.0.1', function () {
            resolve({server: server, port: server.address().port, received: received});
        });
    });
}

async function sentBody(call) {
    var stub = await startStubServer();
    try {
        await call(mockServerClient('127.0.0.1', stub.port));
        assert.equal(stub.received.length, 1);
        return JSON.parse(stub.received[0]);
    } finally {
        stub.server.close();
    }
}

describe('verify times on the wire', function () {
    it('leaves times out of verify with no count', async function () {
        var body = await sentBody(function (client) {
            return client.verify({path: '/a'});
        });
        assert.equal('times' in body, false);
        assert.equal(body.httpRequest.path, '/a');
    });

    it('leaves times out of verifyById, verifyResponse and verifyRequestAndResponse with no count', async function () {
        var calls = [
            function (client) { return client.verifyById({id: 'some-id'}); },
            function (client) { return client.verifyResponse({statusCode: 200}); },
            function (client) { return client.verifyRequestAndResponse({path: '/a'}, {statusCode: 200}); }
        ];
        for (var i = 0; i < calls.length; i++) {
            var body = await sentBody(calls[i]);
            assert.equal('times' in body, false);
        }
    });

    it('sends an explicit count unchanged', async function () {
        assert.deepEqual((await sentBody(function (client) {
            return client.verify({path: '/a'}, 1, 1);
        })).times, {atLeast: 1, atMost: 1});
        assert.deepEqual((await sentBody(function (client) {
            return client.verify({path: '/a'}, 2);
        })).times, {atLeast: 2});
        assert.deepEqual((await sentBody(function (client) {
            return client.verifyResponse({statusCode: 200}, undefined, 3);
        })).times, {atMost: 3});
    });
});
