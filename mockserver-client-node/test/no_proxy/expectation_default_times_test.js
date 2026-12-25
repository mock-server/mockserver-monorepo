'use strict';

// The times and timeToLive each expectation builder sends, against a fake
// MockServer in this process. Left unset, both are left out so the server's
// default (unlimited) applies; a value the caller gives is sent as given.

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var http = require('http');
var WebSocketServer = require('websocket').server;
var mockServerClient = require('../../').mockServerClient;

var CLIENT_ID_TYPE = 'org.mockserver.serialization.model.WebSocketClientIdDTO';

function startFakeMockServer() {
    var sockets = new Set();
    var expectationBodies = [];
    var httpServer = http.createServer(function (req, res) {
        var body = '';
        req.on('data', function (chunk) {
            body += chunk;
        });
        req.on('end', function () {
            if (req.url.indexOf('/mockserver/expectation') === 0) {
                expectationBodies.push(JSON.parse(body));
                res.writeHead(201, {'Content-Type': 'application/json'});
                res.end(JSON.stringify([{id: 'expectation-1'}]));
            } else {
                res.writeHead(404);
                res.end();
            }
        });
    });
    httpServer.on('connection', function (socket) {
        sockets.add(socket);
        socket.on('close', function () {
            sockets.delete(socket);
        });
    });
    var wsServer = new WebSocketServer({httpServer: httpServer, autoAcceptConnections: false});
    wsServer.on('request', function (request) {
        request.accept(null, request.origin).sendUTF(JSON.stringify({
            type: CLIENT_ID_TYPE,
            value: JSON.stringify({clientId: 'client-one'})
        }));
    });
    return new Promise(function (resolve) {
        httpServer.listen(0, '127.0.0.1', function () {
            resolve({
                port: httpServer.address().port,
                expectationBodies: expectationBodies,
                close: function () {
                    wsServer.shutDown();
                    sockets.forEach(function (socket) {
                        socket.destroy();
                    });
                    return new Promise(function (done) {
                        httpServer.close(function () {
                            done();
                        });
                    });
                }
            });
        });
    });
}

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
