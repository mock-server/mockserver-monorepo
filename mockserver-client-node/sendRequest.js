/*
 * mockserver
 * http://mock-server.com
 *
 * Copyright (c) 2014 James Bloom
 * Licensed under the Apache License, Version 2.0
 */
(function () {
    "use strict";

    if (module && require) {
        var Q = require('q');
        var fs = require('fs');

        var defer = function () {
            var promise = (global.protractor && global.protractor.promise.USE_PROMISE_MANAGER !== false) ? global.protractor.promise : Q;
            var deferred = promise.defer();

            if (deferred.fulfill && !deferred.resolve) {
                deferred.resolve = deferred.fulfill;
            }
            return deferred;
        };

        // ------------------------------------------------------------------
        // Control-plane auth + mTLS helpers
        // ------------------------------------------------------------------
        // `clientOptions` is the optional options object threaded through from
        // mockServerClient(host, port, contextPath, tls, caCertPath, options).
        // Recognised keys:
        //   bearerToken           static control-plane JWT (string)
        //   bearerTokenSupplier   function() => string, evaluated per-request
        //                         (so the token can be refreshed)
        //   basicAuthUsername     control-plane Basic username (with basicAuthPassword)
        //   basicAuthPassword     control-plane Basic password; a bearer token wins when both are set
        //   clientCertPemFilePath path to a PEM client certificate (mTLS)
        //   clientKeyPemFilePath  path to a PEM private key (mTLS)
        //   requestTimeoutMillis  how long a request may wait for MockServer (default 60000, 0 for ever)

        // Resolve the bearer token for a single request, preferring the supplier
        // (so a refreshed token is picked up) and falling back to the static
        // token. Returns null when neither is configured or the supplier yields
        // a blank value.
        var resolveBearerToken = function (clientOptions) {
            if (!clientOptions) {
                return null;
            }
            var token = null;
            if (typeof clientOptions.bearerTokenSupplier === 'function') {
                token = clientOptions.bearerTokenSupplier();
            } else if (clientOptions.bearerToken !== undefined && clientOptions.bearerToken !== null) {
                token = clientOptions.bearerToken;
            }
            if (token === undefined || token === null || token === '') {
                return null;
            }
            return String(token);
        };

        // The control-plane Authorization header value: the bearer token when one is configured, else the Basic
        // credentials, else null.
        var resolveAuthorization = function (clientOptions) {
            var token = resolveBearerToken(clientOptions);
            if (token) {
                return 'Bearer ' + token;
            }
            if (clientOptions && typeof clientOptions.basicAuthUsername === 'string' && clientOptions.basicAuthUsername !== '' && clientOptions.basicAuthPassword !== undefined && clientOptions.basicAuthPassword !== null) {
                return 'Basic ' + Buffer.from(clientOptions.basicAuthUsername + ':' + String(clientOptions.basicAuthPassword), 'utf8').toString('base64');
            }
            return null;
        };

        // The mTLS client cert/key TLS options ({cert, key}) for every connection
        // to MockServer, its HTTP requests and its callback WebSocket alike.
        var clientCertificateOptions = function (clientOptions) {
            var options = {};
            if (clientOptions) {
                if (clientOptions.clientCertPemFilePath) {
                    options.cert = fs.readFileSync(clientOptions.clientCertPemFilePath, {encoding: 'utf-8'});
                }
                if (clientOptions.clientKeyPemFilePath) {
                    options.key = fs.readFileSync(clientOptions.clientKeyPemFilePath, {encoding: 'utf-8'});
                }
            }
            return options;
        };

        // Attach the control-plane Authorization header and mTLS client cert/key
        // to a Node http(s) request options object. Mutates and returns options.
        var applyControlPlaneAuth = function (options, clientOptions) {
            var authorization = resolveAuthorization(clientOptions);
            if (authorization) {
                if (!options.headers) {
                    options.headers = {};
                }
                options.headers['Authorization'] = authorization;
            }
            return Object.assign(options, clientCertificateOptions(clientOptions));
        };

        var CA_CERT_FILE = "CertificateAuthorityCertificate.pem";
        var CA_CERT_DOWNLOAD = {
            protocol: 'https:',
            method: 'GET',
            host: "raw.githubusercontent.com",
            path: "/mock-server/mockserver-monorepo/master/mockserver/mockserver-core/src/main/resources/org/mockserver/socket/CertificateAuthorityCertificate.pem",
            port: 443,
        };

        // the one download of the CA certificate in flight, which every request that needs it waits for
        var caCertDownload = null;

        var readCACert = function (certPath) {
            try {
                return {ca: [fs.readFileSync(certPath, {encoding: 'utf-8'})]};
            } catch (e) {
                return {failure: e.message || String(e)};
            }
        };

        var startCACertDownload = function () {
            var description = 'Fetching ' + JSON.stringify(CA_CERT_DOWNLOAD, null, 2);
            var download = {waiters: []};
            var settled = false;
            var tempPath = null;
            var writeStream = null;
            var finish = function (ca, reason) {
                if (settled) {
                    return;
                }
                settled = true;
                if (caCertDownload === download) {
                    caCertDownload = null;
                }
                download.waiters.splice(0).forEach(function (waiter) {
                    waiter(ca, reason);
                });
            };
            // a download that is cut off or abandoned never leaves a truncated certificate for later runs to trust
            var discard = function (reason) {
                if (writeStream) {
                    writeStream.destroy();
                }
                if (tempPath) {
                    fs.unlink(tempPath, function () {
                    });
                }
                finish(null, reason);
            };

            var req = require('https').request(CA_CERT_DOWNLOAD);
            req.once('error', function (error) {
                discard(description + ' failed with error ' + error);
            });
            req.once('response', function (res) {
                if (res.statusCode < 200 || res.statusCode >= 300) {
                    res.resume();
                    finish(null, description + ' failed with HTTP status code ' + res.statusCode);
                    return;
                }
                // written beside its destination and renamed into place only when complete
                tempPath = CA_CERT_FILE.replace(/\.pem$/, '') + '.' + process.pid + '.' + Date.now() + '.tmp.pem';
                writeStream = fs.createWriteStream(tempPath);
                res.once('aborted', function () {
                    discard(description + ' was cut off');
                });
                res.once('error', function (error) {
                    discard(description + ' failed with error ' + error);
                });
                writeStream.once('error', function (error) {
                    discard('Saving ' + CA_CERT_FILE + ' failed with error ' + error);
                });
                // 'finish' follows only the end of a complete response
                writeStream.once('finish', function () {
                    fs.rename(tempPath, CA_CERT_FILE, function (error) {
                        if (error) {
                            discard('Saving ' + CA_CERT_FILE + ' failed with error ' + error);
                        } else if (!settled) {
                            tempPath = null;
                            console.log('Saved ' + CA_CERT_FILE + ' from ' + JSON.stringify(CA_CERT_DOWNLOAD, null, 2));
                            var read = readCACert("./" + CA_CERT_FILE);
                            finish(read.ca, read.failure);
                        }
                    });
                });
                res.pipe(writeStream);
            });
            req.end();

            download.abandon = function () {
                req.destroy();
                discard(description + ' was abandoned');
            };
            return download;
        };

        // Calls back once, with the CA certificates to trust, or with (null, reason) when they cannot be had.
        // With tls, no caCertPath and no CertificateAuthorityCertificate.pem in the working directory, it waits
        // for the one download of MockServer's CA certificate into that file, starting it if none is in flight.
        // Returns {destroy} while waiting for that download: destroy stops this caller waiting (it is not
        // called back), and abandons the download once no caller is waiting for it.
        var downloadCACert = function (tls, caCertPath, callback) {
            if (!tls) {
                callback([]);
                return null;
            }
            if (caCertPath || fs.existsSync('./' + CA_CERT_FILE)) {
                var read = readCACert(caCertPath || "./" + CA_CERT_FILE);
                callback(read.ca || null, read.failure);
                return null;
            }
            var download = caCertDownload || (caCertDownload = startCACertDownload());
            var waiter = function (ca, reason) {
                callback(ca, reason);
            };
            download.waiters.push(waiter);
            return {
                destroy: function () {
                    var index = download.waiters.indexOf(waiter);
                    if (index !== -1) {
                        download.waiters.splice(index, 1);
                        if (download.waiters.length === 0) {
                            download.abandon();
                        }
                    }
                }
            };
        };

        var requestTimeoutMillis = function (clientOptions) {
            return require('./mockServerClient').requestTimeoutMillis(clientOptions);
        };

        var connectionFailure = function (error, host, port) {
            if (error && error.code === "ECONNREFUSED") {
                return "Can't connect to MockServer running on host: \"" + host + "\" and port: \"" + port + "\"";
            }
            // the message, not JSON.stringify (which serialises an Error to "{}"), keeping the string rejection contract
            return (error && error.message) || String(error);
        };

        // A 4xx or 5xx answer rejects with a MockServerError carrying the status, body, kind, problems and fix;
        // its message is the server's text.
        var rejectingErrorStatus = function (deferred, response) {
            if (response.statusCode >= 400 && response.statusCode < 600) {
                var MockServerError = require('./mockServerClient').MockServerError;
                deferred.reject(MockServerError.fromResponse(response.statusCode, response.body));
            } else {
                deferred.resolve(response);
            }
        };

        var resolvingEveryStatus = function (deferred, response) {
            deferred.resolve(response);
        };

        // One control-plane request. It rejects with a string when the CA certificate cannot be had, when the
        // request fails or gets no answer within the request timeout; settleResponse settles an answer
        // ({statusCode, body}).
        var controlPlaneRequest = function (tls, caCertPath, clientOptions, settleResponse) {
            var http = tls ? require('https') : require('http');
            var timeoutMillis = requestTimeoutMillis(clientOptions);
            return function (method, host, port, path, headers, body, settleOverride) {
                var settle = settleOverride || settleResponse;
                var deferred = defer();
                var settled = false;
                var fail = function (reason) {
                    if (!settled) {
                        settled = true;
                        deferred.reject(reason);
                    }
                };
                var caTimer = null;
                var caWait = downloadCACert(tls, caCertPath, function (ca, caFailure) {
                    clearTimeout(caTimer);
                    if (!ca) {
                        fail(caFailure);
                        return;
                    }
                    var options = {
                        protocol: tls ? 'https:' : 'http:',
                        method: method,
                        host: host,
                        path: path,
                        port: port,
                        ca: ca,
                        // asks for MockServer's error JSON; an older server ignores it and answers in text
                        headers: Object.assign({'Accept': 'application/json'}, headers)
                    };
                    // always set, so 0 also overrides the 5 s timeout of Node 19+'s global agent
                    options.timeout = timeoutMillis;
                    var req;
                    try {
                        req = http.request(applyControlPlaneAuth(options, clientOptions));
                    } catch (e) {
                        fail(e.message || String(e));
                        return;
                    }
                    if (timeoutMillis > 0) {
                        // the socket was idle for timeoutMillis, before or while MockServer answered
                        req.once('timeout', function () {
                            fail("MockServer running on host: \"" + host + "\" and port: \"" + port + "\" did not answer " + method + " " + path + " within " + timeoutMillis + "ms");
                            req.destroy();
                        });
                    }
                    req.once('response', function (response) {
                        var data = '';
                        response.on('data', function (chunk) {
                            data += chunk;
                        });
                        response.on('error', function (error) {
                            fail(connectionFailure(error, host, port));
                        });
                        response.on('end', function () {
                            if (!settled) {
                                settled = true;
                                settle(deferred, {
                                    statusCode: response.statusCode,
                                    body: data
                                });
                            }
                        });
                    });
                    req.once('error', function (error) {
                        fail(connectionFailure(error, host, port));
                    });
                    if (body !== undefined) {
                        req.write(body);
                    }
                    req.end();
                });
                if (caWait && timeoutMillis > 0) {
                    caTimer = setTimeout(function () {
                        caWait.destroy();
                        fail("Fetching MockServer's CA certificate from https://" + CA_CERT_DOWNLOAD.host + " did not finish within " + timeoutMillis + "ms");
                    }, timeoutMillis);
                }
                return deferred.promise;
            };
        };

        var jsonBody = function (body) {
            return (typeof body === "string" ? body : JSON.stringify(body || ""));
        };

        var sendRequest = function (tls, caCertPath, clientOptions) {
            var send = controlPlaneRequest(tls, caCertPath, clientOptions, rejectingErrorStatus);
            // resolveCallback, when given, maps the body of every answer to the resolved value
            return function (host, port, path, body, resolveCallback) {
                return send('PUT', host, port, path, {'Content-Type': "application/json; charset=utf-8"}, jsonBody(body), resolveCallback && function (deferred, response) {
                    deferred.resolve(resolveCallback(response.body));
                });
            };
        };

        var sendBinaryRequest = function (tls, caCertPath, clientOptions) {
            var send = controlPlaneRequest(tls, caCertPath, clientOptions, rejectingErrorStatus);
            return function (host, port, path, bodyBuffer, contentType) {
                var body = Buffer.isBuffer(bodyBuffer) ? bodyBuffer : Buffer.from(bodyBuffer || []);
                return send('PUT', host, port, path, {
                    'Content-Type': contentType || "application/octet-stream",
                    'Content-Length': body.length
                }, body);
            };
        };

        var sendGetRequest = function (tls, caCertPath, clientOptions) {
            var send = controlPlaneRequest(tls, caCertPath, clientOptions, rejectingErrorStatus);
            return function (host, port, path) {
                return send('GET', host, port, path);
            };
        };

        var sendDeleteRequest = function (tls, caCertPath, clientOptions) {
            var send = controlPlaneRequest(tls, caCertPath, clientOptions, rejectingErrorStatus);
            return function (host, port, path) {
                return send('DELETE', host, port, path);
            };
        };

        // Like sendRequest, but resolves {statusCode, body} for EVERY answer, including 404 and 406, for the
        // control-plane helpers whose non-2xx answers carry a meaningful body (files/retrieve 404, pact/verify
        // 406). Only a transport failure rejects.
        var sendRawRequest = function (tls, caCertPath, clientOptions) {
            var send = controlPlaneRequest(tls, caCertPath, clientOptions, resolvingEveryStatus);
            return function (host, port, path, body, contentType) {
                return send('PUT', host, port, path, {'Content-Type': contentType || "application/json; charset=utf-8"}, jsonBody(body));
            };
        };

        module.exports = {
            sendRequest: sendRequest,
            sendGetRequest: sendGetRequest,
            sendBinaryRequest: sendBinaryRequest,
            sendDeleteRequest: sendDeleteRequest,
            sendRawRequest: sendRawRequest,
            resolveBearerToken: resolveBearerToken,
            resolveAuthorization: resolveAuthorization,
            clientCertificateOptions: clientCertificateOptions,
            downloadCACert: downloadCACert
        };
    }
})();