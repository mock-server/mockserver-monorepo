'use strict';

/*
 * The Node control-plane transport, against fake servers in this process: what a null request matcher
 * sends, what a rejection carries, the context path, the request timeout, and the download of MockServer's
 * CA certificate when TLS is on and no CA certificate path is given.
 */

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var fs = require('fs');
var http = require('http');
var https = require('https');
var net = require('net');
var os = require('os');
var path = require('path');
var WebSocketServer = require('websocket').server;
var mockServer = require('../../');
var mockServerClient = mockServer.mockServerClient;

var CLIENT_ID_TYPE = 'org.mockserver.serialization.model.WebSocketClientIdDTO';

// {resolved: value}, {rejected: reason} or {pending: true} when neither happens within the deadline
function settledWithin(thenable, millis) {
    return new Promise(function (resolve) {
        var timer = setTimeout(resolve, millis, {pending: true});
        thenable.then(function (value) {
            clearTimeout(timer);
            resolve({resolved: value});
        }, function (reason) {
            clearTimeout(timer);
            resolve({rejected: reason});
        });
    });
}

/*
 * A fake MockServer on 127.0.0.1 that records each request ({method, url, body}) and answers it with
 * `answer(request)` ({status, body}, default 200 with an empty JSON array); a callback WebSocket is
 * accepted and sent a client id.
 */
function startFakeServer(answer) {
    var requests = [];
    var webSocketResources = [];
    var sockets = new Set();
    var server = http.createServer(function (req, res) {
        var body = '';
        req.on('data', function (chunk) {
            body += chunk;
        });
        req.on('end', function () {
            var request = {method: req.method, url: req.url, body: body};
            requests.push(request);
            var answered = (answer && answer(request)) || {status: 200, body: '[]'};
            res.writeHead(answered.status, {'Content-Type': 'text/plain'});
            res.end(answered.body);
        });
    });
    server.on('connection', function (socket) {
        sockets.add(socket);
        socket.on('close', function () {
            sockets.delete(socket);
        });
    });
    var wsServer = new WebSocketServer({httpServer: server, autoAcceptConnections: false});
    wsServer.on('request', function (request) {
        webSocketResources.push(request.resource);
        request.accept(null, request.origin).sendUTF(JSON.stringify({type: CLIENT_ID_TYPE, value: JSON.stringify({clientId: 'client-one'})}));
    });
    return new Promise(function (resolve) {
        server.listen(0, '127.0.0.1', function () {
            resolve({
                port: server.address().port,
                requests: requests,
                webSocketResources: webSocketResources,
                close: function () {
                    wsServer.shutDown();
                    sockets.forEach(function (socket) {
                        socket.destroy();
                    });
                    return new Promise(function (done) {
                        server.close(function () {
                            done();
                        });
                    });
                }
            });
        });
    });
}

// a server that accepts each connection and never answers
function startSilentServer() {
    var sockets = new Set();
    var server = net.createServer(function (socket) {
        sockets.add(socket);
        socket.on('error', function () {
        });
    });
    return new Promise(function (resolve) {
        server.listen(0, '127.0.0.1', function () {
            resolve({
                port: server.address().port,
                close: function () {
                    sockets.forEach(function (socket) {
                        socket.destroy();
                    });
                    return new Promise(function (done) {
                        server.close(function () {
                            done();
                        });
                    });
                }
            });
        });
    });
}

async function withFakeServer(answer, test) {
    var server = await startFakeServer(answer);
    try {
        await test(server);
    } finally {
        await server.close();
    }
}

describe('a null request matcher', {timeout: 30000}, function () {
    var calls = {
        'clear(null)': function (client) {
            return client.clear(null);
        },
        'clear(null, "LOG")': function (client) {
            return client.clear(null, 'LOG');
        },
        'retrieveRecordedRequests(null)': function (client) {
            return client.retrieveRecordedRequests(null);
        },
        'retrieveRecordedRequestsAndResponses(null)': function (client) {
            return client.retrieveRecordedRequestsAndResponses(null);
        },
        'retrieveActiveExpectations(null)': function (client) {
            return client.retrieveActiveExpectations(null);
        },
        'retrieveRecordedExpectations(null)': function (client) {
            return client.retrieveRecordedExpectations(null);
        }
    };

    Object.keys(calls).forEach(function (name) {
        it(name + ' sends the match-all matcher {}, as undefined does', async function () {
            await withFakeServer(null, async function (server) {
                var outcome = await settledWithin(calls[name](mockServerClient('127.0.0.1', server.port)), 5000);
                assert.ok(outcome.resolved !== undefined, JSON.stringify(outcome));
                assert.equal(server.requests.length, 1);
                assert.equal(server.requests[0].body, '{}');
            });
        });
    });

    it('clear(null) with default request headers sends only those headers', async function () {
        await withFakeServer(null, async function (server) {
            var client = mockServerClient('127.0.0.1', server.port);
            client.setDefaultHeaders(undefined, [{name: 'X-Tenant', values: ['a']}]);
            var outcome = await settledWithin(client.clear(null), 5000);
            assert.ok(outcome.resolved !== undefined, JSON.stringify(outcome));
            assert.deepEqual(JSON.parse(server.requests[0].body), {headers: [{name: 'X-Tenant', values: ['a']}]});
        });
    });
});

describe('a rejection for an error status', {timeout: 30000}, function () {
    // one call per transport: PUT with a JSON body, GET, DELETE and PUT with a binary body
    var calls = {
        'PUT': function (client) {
            return client.clear('/somePath');
        },
        'GET': function (client) {
            return client.scrapeMetrics();
        },
        'DELETE': function (client) {
            return client.deleteLoadScenario('someScenario');
        },
        'binary PUT': function (client) {
            return client.uploadGrpcDescriptor(Buffer.from([1, 2, 3]));
        }
    };

    Object.keys(calls).forEach(function (name) {
        [
            {status: 400, body: 'incorrect request matcher json format', message: 'incorrect request matcher json format'},
            {status: 404, body: 'no load scenario named someScenario', message: '404 Not Found'},
            {status: 404, body: '', message: '404 Not Found'},
            {status: 500, body: 'java.lang.IllegalStateException: boom', message: 'java.lang.IllegalStateException: boom'}
        ].forEach(function (answer) {
            it(name + ' carries the status and body of a ' + answer.status + (answer.body ? '' : ' with no body'), async function () {
                await withFakeServer(function () {
                    return answer;
                }, async function (server) {
                    var outcome = await settledWithin(calls[name](mockServerClient('127.0.0.1', server.port)), 5000);
                    assert.ok(outcome.rejected instanceof mockServer.MockServerError, JSON.stringify(outcome));
                    assert.ok(outcome.rejected instanceof Error);
                    assert.equal(outcome.rejected.statusCode, answer.status);
                    assert.equal(outcome.rejected.body, answer.body);
                    assert.equal(outcome.rejected.message, answer.message);
                    assert.equal(String(outcome.rejected), answer.message);
                });
            });
        });
    });

    it('a failed verify carries the 406 and the simplified failure message', async function () {
        var failure = 'Request not found at least once, expected:<{\n  "path" : "/somePath"\n}> but was:<[ ]>';
        await withFakeServer(function () {
            return {status: 406, body: failure};
        }, async function (server) {
            var outcome = await settledWithin(mockServerClient('127.0.0.1', server.port).verify({path: '/somePath'}), 5000);
            assert.ok(outcome.rejected instanceof mockServer.MockServerError, JSON.stringify(outcome));
            assert.equal(outcome.rejected.statusCode, 406);
            assert.equal(outcome.rejected.body, failure);
            assert.equal(String(outcome.rejected), 'Request not found at least once');
        });
    });

    it('a verify MockServer refuses carries the 400', async function () {
        await withFakeServer(function () {
            return {status: 400, body: 'incorrect verification json format'};
        }, async function (server) {
            var outcome = await settledWithin(mockServerClient('127.0.0.1', server.port).verify({path: '/somePath'}), 5000);
            assert.equal(outcome.rejected.statusCode, 400);
            assert.equal(String(outcome.rejected), 'incorrect verification json format');
        });
    });

    it('a request that gets no answer still rejects with a string', async function () {
        var server = await startFakeServer(null);
        var port = server.port;
        await server.close();
        var outcome = await settledWithin(mockServerClient('127.0.0.1', port).reset(), 5000);
        assert.deepEqual(outcome, {rejected: "Can't connect to MockServer running on host: \"127.0.0.1\" and port: \"" + port + "\""});
    });
});

describe('the context path', {timeout: 30000}, function () {
    ['/api', 'api', '/api/', 'api/'].forEach(function (contextPath) {
        it('"' + contextPath + '" prefixes every control-plane request with /api', async function () {
            await withFakeServer(null, async function (server) {
                var client = mockServerClient('127.0.0.1', server.port, contextPath);
                await client.reset();
                await client.scrapeMetrics();
                await client.deleteLoadScenario('someScenario');
                assert.deepEqual(server.requests.map(function (request) {
                    return request.method + ' ' + request.url;
                }), ['PUT /api/mockserver/reset', 'GET /api/mockserver/metrics', 'DELETE /api/mockserver/loadScenario/someScenario']);
            });
        });
    });

    it('opens the callback WebSocket under the context path with a single slash', async function () {
        await withFakeServer(function () {
            return {status: 201, body: '[{"id":"expectation-1"}]'};
        }, async function (server) {
            var client = mockServerClient('127.0.0.1', server.port, '/api/');
            try {
                var outcome = await settledWithin(client.mockWithCallback({path: '/some'}, function () {
                    return {statusCode: 200};
                }), 5000);
                assert.ok(outcome.resolved !== undefined, JSON.stringify(outcome));
                assert.deepEqual(server.webSocketResources, ['/api/_mockserver_callback_websocket']);
                assert.deepEqual(server.requests.map(function (request) {
                    return request.url;
                }), ['/api/mockserver/expectation']);
            } finally {
                await client.close();
            }
        });
    });

    it('with no context path, requests and the callback WebSocket go to the root', async function () {
        await withFakeServer(function () {
            return {status: 201, body: '[{"id":"expectation-1"}]'};
        }, async function (server) {
            var client = mockServerClient('127.0.0.1', server.port);
            try {
                await client.mockWithCallback({path: '/some'}, function () {
                    return {statusCode: 200};
                });
                assert.deepEqual(server.webSocketResources, ['/_mockserver_callback_websocket']);
                assert.deepEqual(server.requests.map(function (request) {
                    return request.url;
                }), ['/mockserver/expectation']);
            } finally {
                await client.close();
            }
        });
    });
});

describe('the request timeout', {timeout: 30000}, function () {
    it('rejects a request MockServer accepts but never answers, after requestTimeoutMillis', async function () {
        var server = await startSilentServer();
        try {
            var started = Date.now();
            var outcome = await settledWithin(mockServerClient('127.0.0.1', server.port, undefined, false, undefined, {requestTimeoutMillis: 300}).reset(), 5000);
            var elapsed = Date.now() - started;
            assert.deepEqual(outcome, {rejected: "MockServer running on host: \"127.0.0.1\" and port: \"" + server.port + "\" did not answer PUT /mockserver/reset within 300ms"});
            assert.ok(elapsed >= 250, 'rejected after ' + elapsed + 'ms, before its timeout');
        } finally {
            await server.close();
        }
    });

    it('rejects a GET and a DELETE the same way', async function () {
        var server = await startSilentServer();
        try {
            var client = mockServerClient('127.0.0.1', server.port, undefined, false, undefined, {requestTimeoutMillis: 200});
            var get = await settledWithin(client.scrapeMetrics(), 5000);
            var remove = await settledWithin(client.deleteLoadScenario('someScenario'), 5000);
            assert.match(String(get.rejected), /did not answer GET \/mockserver\/metrics within 200ms/);
            assert.match(String(remove.rejected), /did not answer DELETE \/mockserver\/loadScenario\/someScenario within 200ms/);
        } finally {
            await server.close();
        }
    });

    it('defaults to 60000ms', async function () {
        var originalRequest = http.request;
        var timeouts = [];
        http.request = function (options) {
            timeouts.push(options.timeout);
            return originalRequest.apply(http, arguments);
        };
        try {
            await withFakeServer(null, async function (server) {
                await mockServerClient('127.0.0.1', server.port).reset();
            });
        } finally {
            http.request = originalRequest;
        }
        assert.deepEqual(timeouts, [60000]);
    });

    // longer than the 5 s socket timeout of the global agent on Node 19 and later
    it('with 0, waits for an answer beyond the global agent timeout', async function () {
        var server = await startSilentServer();
        try {
            var outcome = await settledWithin(mockServerClient('127.0.0.1', server.port, undefined, false, undefined, {requestTimeoutMillis: 0}).reset(), 8000);
            assert.deepEqual(outcome, {pending: true});
        } finally {
            await server.close();
        }
    });
});

/*
 * TLS with no CA path downloads MockServer's CA certificate into the working directory. Each test sends
 * that download to a local HTTP server answering with `answer(req, res)`, from an empty working directory
 * of its own; `downloads` counts the downloads that reached it.
 */
async function withCaDownload(answer, test) {
    var sockets = new Set();
    var downloads = {count: 0};
    var server = http.createServer(function (req, res) {
        downloads.count++;
        answer(req, res);
    });
    server.on('connection', function (socket) {
        sockets.add(socket);
    });
    await new Promise(function (resolve) {
        server.listen(0, '127.0.0.1', resolve);
    });
    var originalRequest = https.request;
    // only the download goes to the local server; any other https request fails as if refused
    https.request = function (options) {
        if (options.host === 'raw.githubusercontent.com') {
            return http.request({host: '127.0.0.1', port: server.address().port, method: options.method, path: options.path});
        }
        return http.request(Object.assign({}, options, {protocol: 'http:', host: '127.0.0.1', port: 1}));
    };
    var originalDirectory = process.cwd();
    var directory = fs.mkdtempSync(path.join(os.tmpdir(), 'mockserver-ca-download-'));
    process.chdir(directory);
    try {
        await test(directory, downloads);
    } finally {
        process.chdir(originalDirectory);
        https.request = originalRequest;
        sockets.forEach(function (socket) {
            socket.destroy();
        });
        await new Promise(function (resolve) {
            server.close(resolve);
        });
        fs.rmSync(directory, {recursive: true, force: true});
    }
}

var CA_PEM = '-----BEGIN CERTIFICATE-----\n' + 'A'.repeat(1000) + '\n-----END CERTIFICATE-----\n';

describe('downloading the CA certificate for a control-plane request', {timeout: 30000}, function () {
    it('rejects, naming the download, when the download fails', async function () {
        var originalRequest = https.request;
        var originalDirectory = process.cwd();
        var directory = fs.mkdtempSync(path.join(os.tmpdir(), 'mockserver-ca-download-'));
        process.chdir(directory);
        https.request = function () {
            var request = new (require('events').EventEmitter)();
            request.end = function () {
                setImmediate(function () {
                    request.emit('error', new Error('getaddrinfo ENOTFOUND raw.githubusercontent.com'));
                });
            };
            request.destroy = function () {
            };
            return request;
        };
        try {
            var outcome = await settledWithin(mockServerClient('127.0.0.1', 1080, undefined, true).reset(), 1000);
            assert.ok(outcome.rejected, JSON.stringify(outcome));
            assert.match(String(outcome.rejected), /^Fetching [\s\S]*raw\.githubusercontent\.com[\s\S]* failed with error Error: getaddrinfo ENOTFOUND/);
        } finally {
            https.request = originalRequest;
            process.chdir(originalDirectory);
            fs.rmSync(directory, {recursive: true, force: true});
        }
    });

    it('rejects, naming the download, when the download is answered 404', async function () {
        await withCaDownload(function (req, res) {
            res.writeHead(404);
            res.end('Not Found');
        }, async function (directory) {
            var client = mockServerClient('127.0.0.1', 1080, undefined, true);
            var calls = [client.reset(), client.scrapeMetrics(), client.deleteLoadScenario('someScenario'), client.uploadGrpcDescriptor(Buffer.from([1]))];
            var outcomes = await Promise.all(calls.map(function (call) {
                return settledWithin(call, 1000);
            }));
            outcomes.forEach(function (outcome) {
                assert.ok(outcome.rejected, JSON.stringify(outcome));
                assert.match(String(outcome.rejected), /^Fetching [\s\S]* failed with HTTP status code 404$/);
            });
            assert.deepEqual(fs.readdirSync(directory), []);
        });
    });

    it('rejects when the download does not finish within the request timeout', async function () {
        await withCaDownload(function (req, res) {
            res.writeHead(200, {'Content-Length': Buffer.byteLength(CA_PEM)});
            res.write(CA_PEM.substring(0, 100));
        }, async function (directory) {
            var outcome = await settledWithin(mockServerClient('127.0.0.1', 1080, undefined, true, undefined, {requestTimeoutMillis: 300}).reset(), 2000);
            assert.equal(outcome.rejected, "Fetching MockServer's CA certificate from https://raw.githubusercontent.com did not finish within 300ms");
            await new Promise(function (resolve) {
                setTimeout(resolve, 200);
            });
            assert.deepEqual(fs.readdirSync(directory), []);
        });
    });

    it('downloads once for concurrent first requests, and each of them uses the saved certificate', async function () {
        await withCaDownload(function (req, res) {
            res.writeHead(200, {'Content-Length': Buffer.byteLength(CA_PEM)});
            res.write(CA_PEM.substring(0, 500));
            setTimeout(function () {
                res.end(CA_PEM.substring(500));
            }, 200);
        }, async function (directory, downloads) {
            var originalHttpRequest = http.request;
            var cas = [];
            http.request = function (options) {
                if (options.path && options.path.indexOf('/mockserver/') === 0) {
                    cas.push(options.ca);
                }
                return originalHttpRequest.apply(http, arguments);
            };
            try {
                var client = mockServerClient('127.0.0.1', 1080, undefined, true);
                var outcomes = await Promise.all([1, 2, 3, 4, 5].map(function () {
                    return settledWithin(client.reset(), 5000);
                }));
                outcomes.forEach(function (outcome) {
                    // the certificate was read, so each request went on to MockServer
                    assert.ok(outcome.rejected !== undefined, JSON.stringify(outcome));
                    assert.doesNotMatch(String(outcome.rejected), /Fetching|ENOENT|certificate/);
                });
            } finally {
                http.request = originalHttpRequest;
            }
            assert.equal(downloads.count, 1);
            assert.equal(cas.length, 5);
            cas.forEach(function (ca) {
                assert.deepEqual(ca, [CA_PEM]);
            });
            assert.deepEqual(fs.readdirSync(directory), ['CertificateAuthorityCertificate.pem']);
        });
    });
});
