'use strict';

// What mockSimpleResponse, and the builders that take a path string, send, against a fake
// MockServer in this process. Only the fields the caller set are sent; the server applies its
// defaults (status code 200, no delay, match any method, body, cookie and query string) to the rest.

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var mockServerClient = require('../../').mockServerClient;
var startFakeMockServer = require('../lib/fake_mock_server').startFakeMockServer;

async function sentExpectation(build) {
    var server = await startFakeMockServer();
    var client = mockServerClient('127.0.0.1', server.port);
    try {
        await build(client);
        assert.equal(server.expectationBodies.length, 1);
        return server.expectationBodies[0];
    } finally {
        await client.close();
        await server.close();
    }
}

describe('mockSimpleResponse on the wire', {timeout: 60000}, function () {
    it('sends only the path, status code and body it is given', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', {name: 'value'}, 203);
        });
        assert.deepEqual(body, {
            httpRequest: {path: '/p'},
            httpResponse: {statusCode: 203, body: '{"name":"value"}'}
        });
    });

    it('sends a string body as it is, without adding quotes', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', 'hello');
        });
        assert.equal(body.httpResponse.body, 'hello');
    });

    [[[1, 'two'], '[1,"two"]'], [42, '42'], [false, 'false']].forEach(function (example) {
        it('sends the body ' + example[1] + ' as its JSON text', async function () {
            var body = await sentExpectation(function (client) {
                return client.mockSimpleResponse('/p', example[0]);
            });
            assert.equal(body.httpResponse.body, example[1]);
        });
    });

    it('leaves the status code out when it is not given, so the server returns 200', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', 'hello');
        });
        assert.equal('statusCode' in body.httpResponse, false);
    });

    it('sends an empty response when neither body nor status code is given', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p');
        });
        assert.deepEqual(body, {httpRequest: {path: '/p'}, httpResponse: {}});
    });

    it('sends a status code of 0 as given, for the server to reject', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', 'hello', 0);
        });
        assert.equal(body.httpResponse.statusCode, 0);
    });

    it('treats a null body and status code as not given', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', null, null);
        });
        assert.deepEqual(body.httpResponse, {});
    });

    it('still adds the headers given to setDefaultHeaders', async function () {
        var responseHeaders = [{name: 'Cache-Control', values: ['no-cache']}];
        var requestHeaders = [{name: 'sessionId', values: ['one']}];
        var body = await sentExpectation(function (client) {
            return client.setDefaultHeaders(responseHeaders, requestHeaders).mockSimpleResponse('/p', 'hello');
        });
        assert.deepEqual(body, {
            httpRequest: {path: '/p', headers: requestHeaders},
            httpResponse: {body: 'hello', headers: responseHeaders}
        });
    });
});

describe('a path-string request matcher on the wire', {timeout: 60000}, function () {
    it('when(...).respond sends only the path and the response it is given', async function () {
        var body = await sentExpectation(function (client) {
            return client.when('/p').respond({statusCode: 201});
        });
        assert.deepEqual(body.httpRequest, {path: '/p'});
        assert.deepEqual(body.httpResponse, {statusCode: 201});
    });

    it('respondWithClassCallback sends only the path', async function () {
        var body = await sentExpectation(function (client) {
            return client.respondWithClassCallback('/p', 'com.example.Callback');
        });
        assert.deepEqual(body.httpRequest, {path: '/p'});
    });

    it('respondWithSse sends only the path', async function () {
        var body = await sentExpectation(function (client) {
            return client.respondWithSse('/p', {events: [{data: 'one'}]});
        });
        assert.deepEqual(body.httpRequest, {path: '/p'});
    });
});
