'use strict';

// A fake MockServer in this process that records each expectation body the client sends, so a
// test can check exactly what goes on the wire. It answers the callback WebSocket with a client id.

var http = require('http');
var WebSocketServer = require('websocket').server;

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

module.exports = {
    startFakeMockServer: startFakeMockServer
};
