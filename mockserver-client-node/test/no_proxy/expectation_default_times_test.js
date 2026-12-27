'use strict';

// The times and timeToLive each expectation builder sends, against a fake
// MockServer in this process. Left unset, both are left out so the server's
// default (unlimited) applies; a value the caller gives is sent as given.

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var mockServerClient = require('../../').mockServerClient;
var startFakeMockServer = require('../lib/fake_mock_server').startFakeMockServer;

// the expectation the call sends; times, priority and timeToLive are passed on to the builder
async function sentExpectation(build, times, timeToLive) {
    var server = await startFakeMockServer();
    var client = mockServerClient('127.0.0.1', server.port);
    try {
        await build(client, times, timeToLive);
        assert.equal(server.expectationBodies.length, 1);
        return server.expectationBodies[0];
    } finally {
        await client.close();
        await server.close();
    }
}

function respondHandler() {
    return {statusCode: 200};
}

function forwardHandler(request) {
    return request;
}

var builders = {
    'when().respond': function (client, times, timeToLive) {
        return client.when({path: '/p'}, times, timeToLive).respond({statusCode: 200});
    },
    'when().forward': function (client, times, timeToLive) {
        return client.when({path: '/p'}, times, timeToLive).forward({host: 'localhost', port: 8081});
    },
    'when().error': function (client, times, timeToLive) {
        return client.when({path: '/p'}, times, timeToLive).error({dropConnection: true});
    },
    'when().callback': function (client, times, timeToLive) {
        return client.when({path: '/p'}, times, timeToLive).callback(respondHandler);
    },
    'when().forwardCallback': function (client, times, timeToLive) {
        return client.when({path: '/p'}, times, timeToLive).forwardCallback(forwardHandler);
    },
    'mockWithCallback': function (client, times, timeToLive) {
        return client.mockWithCallback({path: '/p'}, respondHandler, times, undefined, timeToLive);
    },
    'mockWithForwardCallback': function (client, times, timeToLive) {
        return client.mockWithForwardCallback({path: '/p'}, forwardHandler, times, undefined, timeToLive);
    },
    'mockWithForwardAndResponseCallback': function (client, times, timeToLive) {
        return client.mockWithForwardAndResponseCallback({path: '/p'}, forwardHandler, function (request, response) {
            return response;
        }, times, undefined, timeToLive);
    },
    'respondWithClassCallback': function (client, times, timeToLive) {
        return client.respondWithClassCallback('/p', 'com.example.Callback', times, undefined, timeToLive);
    },
    'forwardWithClassCallback': function (client, times, timeToLive) {
        return client.forwardWithClassCallback('/p', 'com.example.Callback', times, undefined, timeToLive);
    },
    'respondWithSse': function (client, times, timeToLive) {
        return client.respondWithSse('/p', {events: [{data: 'one'}]}, times, undefined, timeToLive);
    },
    'respondWithWebSocket': function (client, times, timeToLive) {
        return client.respondWithWebSocket('/p', {messages: [{text: 'one'}]}, times, undefined, timeToLive);
    },
    'respondWithDns': function (client, times, timeToLive) {
        return client.respondWithDns({dnsName: 'example.com'}, {responseCode: 'NOERROR'}, times, undefined, timeToLive);
    },
    'respondWithBinary': function (client, times, timeToLive) {
        return client.respondWithBinary({binary: 'AAE='}, {binaryResponse: 'AAE='}, times, undefined, timeToLive);
    },
    'respondWithGrpcStream': function (client, times, timeToLive) {
        return client.respondWithGrpcStream('/p', {messages: [{json: '{}'}]}, times, undefined, timeToLive);
    }
};

describe('expectation times and timeToLive on the wire', {timeout: 60000}, function () {
    it('mockSimpleResponse leaves times and timeToLive out', async function () {
        var body = await sentExpectation(function (client) {
            return client.mockSimpleResponse('/p', {name: 'value'}, 203);
        });
        assert.equal('times' in body, false);
        assert.equal('timeToLive' in body, false);
        assert.equal(body.httpResponse.statusCode, 203);
    });

    Object.keys(builders).forEach(function (name) {
        it(name + ' leaves times and timeToLive out when they are not given', async function () {
            var body = await sentExpectation(builders[name]);
            assert.equal('times' in body, false);
            assert.equal('timeToLive' in body, false);
        });

        it(name + ' leaves times and timeToLive out when they are null', async function () {
            var body = await sentExpectation(builders[name], null, null);
            assert.equal('times' in body, false);
            assert.equal('timeToLive' in body, false);
        });

        it(name + ' sends a count as that many matches', async function () {
            var body = await sentExpectation(builders[name], 2);
            assert.deepEqual(body.times, {remainingTimes: 2, unlimited: false});
        });

        it(name + ' sends times and timeToLive objects unchanged', async function () {
            var body = await sentExpectation(builders[name], {remainingTimes: 4, unlimited: false}, {timeUnit: 'SECONDS', timeToLive: 30, unlimited: false});
            assert.deepEqual(body.times, {remainingTimes: 4, unlimited: false});
            assert.deepEqual(body.timeToLive, {timeUnit: 'SECONDS', timeToLive: 30, unlimited: false});
        });
    });
});
