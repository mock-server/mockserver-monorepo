'use strict';

/*
 * Live TLS tests for the HTTP control plane against a real MockServer.
 *
 * MOCKSERVER_TLS_URL names a MockServer whose CA is test-fixtures/tls/ca.pem;
 * MOCKSERVER_MTLS_URL names one that also requires a client certificate signed
 * by that CA. See test-fixtures/tls/README.md for how to start both. The client
 * has no option to skip certificate verification, so there is no insecure case.
 */

var { describe, it } = require('node:test');
var assert = require('node:assert/strict');
var crypto = require('node:crypto');
var path = require('node:path');

var mockServerClient = require('../../').mockServerClient;

var FIXTURES = path.resolve(__dirname, '..', '..', '..', 'test-fixtures', 'tls');
var CA = path.join(FIXTURES, 'ca.pem');
var OTHER_CA = path.join(FIXTURES, 'other-ca.pem');
var CLIENT_OPTIONS = {
    clientCertPemFilePath: path.join(FIXTURES, 'leaf-cert.pem'),
    clientKeyPemFilePath: path.join(FIXTURES, 'leaf-key.pem')
};

function server(envName) {
    var url = process.env[envName];
    if (!url) {
        if (process.env.MOCKSERVER_REQUIRE_SERVER === 'true') {
            throw new Error('MOCKSERVER_REQUIRE_SERVER=true but ' + envName + ' is not set');
        }
        return null;
    }
    var parsed = new URL(url);
    return {host: parsed.hostname, port: parseInt(parsed.port, 10)};
}

var tls = server('MOCKSERVER_TLS_URL');
var mtls = server('MOCKSERVER_MTLS_URL');

async function roundTrip(client) {
    var requestPath = '/tls-live-' + crypto.randomUUID();
    await client.mockAnyResponse({
        httpRequest: {path: requestPath},
        httpResponse: {statusCode: 200}
    });
    var active = await client.retrieveActiveExpectations({path: requestPath});
    assert.equal(active.length, 1);
    await client.clear({path: requestPath}, 'ALL');
}

describe('control plane over TLS', {skip: tls ? false : 'MOCKSERVER_TLS_URL not set'}, function () {
    it('succeeds with the MockServer CA trusted', async function () {
        await roundTrip(mockServerClient(tls.host, tls.port, undefined, true, CA));
    });

    it('rejects a server not signed by the configured CA', async function () {
        await assert.rejects(
            mockServerClient(tls.host, tls.port, undefined, true, OTHER_CA).reset(),
            function (reason) {
                return /certificate/i.test(String(reason));
            }
        );
    });
});

describe('control plane over mutual TLS', {skip: mtls ? false : 'MOCKSERVER_MTLS_URL not set'}, function () {
    it('succeeds with a client certificate', async function () {
        await roundTrip(mockServerClient(mtls.host, mtls.port, undefined, true, CA, CLIENT_OPTIONS));
    });

    it('fails without a client certificate', async function () {
        await assert.rejects(
            mockServerClient(mtls.host, mtls.port, undefined, true, CA).reset(),
            function (reason) {
                return /certificate required/i.test(String(reason));
            }
        );
    });
});
