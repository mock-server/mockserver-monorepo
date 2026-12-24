'use strict';

/*
 * Unit test (no running server) that openAPIExpectation() sends the optional specKey to
 * PUT /mockserver/openapi unchanged, so a re-imported spec replaces its previous version.
 */

var { describe, it, beforeEach, afterEach } = require('node:test');
var assert = require('node:assert/strict');

var sendRequestModule = require('../../sendRequest');
var mockServerClient = require('../../').mockServerClient;

process.on('unhandledRejection', function () {});

var captured;
var originalSend;

beforeEach(function () {
    captured = [];
    originalSend = sendRequestModule.sendRequest;
    sendRequestModule.sendRequest = function () {
        return function (host, port, path, jsonBody) {
            captured.push({ path: path, body: jsonBody });
            return Promise.resolve({ statusCode: 201, body: '[]' });
        };
    };
});

afterEach(function () {
    sendRequestModule.sendRequest = originalSend;
});

describe('client.openAPIExpectation specKey', function () {
    it('sends the specKey with the spec to /mockserver/openapi', async function () {
        var client = mockServerClient('localhost', 1080);

        await client.openAPIExpectation({ specUrlOrPayload: 'openapi: 3.0.0', specKey: 'petstore' });

        assert.equal(captured.length, 1);
        assert.equal(captured[0].path, '/mockserver/openapi');
        var body = typeof captured[0].body === 'string' ? JSON.parse(captured[0].body) : captured[0].body;
        assert.deepEqual(body, { specUrlOrPayload: 'openapi: 3.0.0', specKey: 'petstore' });
    });

    it('sends no specKey when none is given', async function () {
        var client = mockServerClient('localhost', 1080);

        await client.openAPIExpectation({ specUrlOrPayload: 'openapi: 3.0.0' });

        var body = typeof captured[0].body === 'string' ? JSON.parse(captured[0].body) : captured[0].body;
        assert.equal(Object.prototype.hasOwnProperty.call(body, 'specKey'), false);
    });
});
