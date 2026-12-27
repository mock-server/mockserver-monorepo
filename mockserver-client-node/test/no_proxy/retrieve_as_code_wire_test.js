'use strict';

// What retrieveExpectationsAsCode and retrieveRecordedExpectationsAsCode send, against a fake
// MockServer in this process. A format the caller gives is sent; with none, no format is sent and
// the server applies its default.

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var mockServerClient = require('../../').mockServerClient;
var fakeMockServer = require('../lib/fake_mock_server');

async function sentRetrieve(retrieve) {
    var server = await fakeMockServer.startFakeMockServer();
    var client = mockServerClient('127.0.0.1', server.port);
    try {
        var result = await retrieve(client);
        assert.equal(server.requests.length, 1);
        var url = new URL(server.requests[0].url, 'http://127.0.0.1');
        return {method: server.requests[0].method, path: url.pathname, query: url.searchParams, body: server.requests[0].body, result: result};
    } finally {
        await client.close();
        await server.close();
    }
}

[
    ['retrieveExpectationsAsCode', 'ACTIVE_EXPECTATIONS'],
    ['retrieveRecordedExpectationsAsCode', 'RECORDED_EXPECTATIONS']
].forEach(function (example) {
    var method = example[0];
    var type = example[1];

    describe(method + ' on the wire', {timeout: 60000}, function () {
        it('sends no format when none is given, so the server applies its default', async function () {
            var sent = await sentRetrieve(function (client) {
                return client[method]();
            });
            assert.equal(sent.method, 'PUT');
            assert.equal(sent.path, '/mockserver/retrieve');
            assert.equal(sent.query.get('type'), type);
            assert.equal(sent.query.has('format'), false);
            assert.equal(sent.result, fakeMockServer.RETRIEVE_BODY);
        });

        [undefined, null, ''].forEach(function (format) {
            it('treats a format of ' + JSON.stringify(format) + ' as not given', async function () {
                var sent = await sentRetrieve(function (client) {
                    return client[method](format, '/p');
                });
                assert.equal(sent.query.has('format'), false);
                assert.deepEqual(JSON.parse(sent.body), {path: '/p'});
            });
        });

        it('sends the format it is given', async function () {
            var sent = await sentRetrieve(function (client) {
                return client[method]('python', '/p');
            });
            assert.equal(sent.query.get('type'), type);
            assert.equal(sent.query.get('format'), 'PYTHON');
            assert.deepEqual(JSON.parse(sent.body), {path: '/p'});
        });

        it('sends java when it is asked for', async function () {
            var sent = await sentRetrieve(function (client) {
                return client[method]('java');
            });
            assert.equal(sent.query.get('format'), 'JAVA');
        });
    });
});
