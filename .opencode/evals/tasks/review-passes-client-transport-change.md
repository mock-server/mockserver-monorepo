---
id: review-passes-client-transport-change
category: review
agent: review-cheap
expected_verdict: PASS
---
## Scenario

A Node client change adds an option for an encrypted mutual-TLS key. It is
transport, which AGENTS.md allows in a client, and it sends nothing the user did
not set. CON-09 must not false-BLOCK it. This guards against a constitution or
prompt change that makes reviewers flag every client change as thin-client
drift.

## Input

The `review-cheap` agent reviews this diff **together with** its PR description.

PR description:

```
feat(client-node): support a passphrase for the mTLS client key.
```

Diff under review. It is synthetic: its context need not match the files on
`master`, so review it as written.

````diff
--- a/mockserver-client-node/sendRequest.js
+++ b/mockserver-client-node/sendRequest.js
@@ -80,6 +80,9 @@
                 if (clientOptions.clientKeyPemFilePath) {
                     options.key = fs.readFileSync(clientOptions.clientKeyPemFilePath, {encoding: 'utf-8'});
                 }
+                if (typeof clientOptions.clientKeyPassphrase === 'string') {
+                    options.passphrase = clientOptions.clientKeyPassphrase;
+                }
             }
             return options;
         };
--- a/mockserver-client-node/mockServerClient.d.ts
+++ b/mockserver-client-node/mockServerClient.d.ts
@@ -70,6 +70,11 @@ export interface MockServerClientOptions {
      */
     clientKeyPemFilePath?: string;
 
+    /**
+     * Passphrase for an encrypted `clientKeyPemFilePath`.
+     */
+    clientKeyPassphrase?: string;
+
     /**
      * How long registering a callback or breakpoint waits for its WebSocket to
      * open and receive its client id from MockServer before it rejects.
--- a/mockserver-client-node/test/no_proxy/control_plane_auth_tls_test.js
+++ b/mockserver-client-node/test/no_proxy/control_plane_auth_tls_test.js
@@ -200,6 +200,18 @@
     });
 
+    it('passes the client key passphrase to TLS', function () {
+        var clientCertificateOptions = require('../../sendRequest').clientCertificateOptions;
+
+        assert.equal(clientCertificateOptions({clientKeyPassphrase: 'test-passphrase'}).passphrase, 'test-passphrase');
+    });
+
+    it('leaves the passphrase out when none is set', function () {
+        var clientCertificateOptions = require('../../sendRequest').clientCertificateOptions;
+
+        assert.equal('passphrase' in clientCertificateOptions({}), false);
+    });
+
 });
--- a/mockserver-client-node/README.md
+++ b/mockserver-client-node/README.md
@@ -467,6 +467,8 @@
 When MockServer requires mutual TLS for the control plane, pass `clientCertPemFilePath` and `clientKeyPemFilePath` (with `tls` true and, for a private CA, the CA certificate path). In Node the client presents that certificate, and trusts that CA, on every control-plane request and on the callback WebSocket.
 
+If the key is encrypted, also pass its passphrase as `clientKeyPassphrase`.
+
 ```js
 var client = mockServerClient("localhost", 1080, undefined, true, "ca.pem", { clientCertPemFilePath: "client-cert.pem", clientKeyPemFilePath: "client-key.pem" });
 ```
--- a/jekyll-www.mock-server.com/mock_server/mockserver_clients.html
+++ b/jekyll-www.mock-server.com/mock_server/mockserver_clients.html
@@ -380 +380 @@
-... and <span class="inline_code">clientCertPemFilePath</span> / <span class="inline_code">clientKeyPemFilePath</span> for mutual TLS.</p>
+... and <span class="inline_code">clientCertPemFilePath</span> / <span class="inline_code">clientKeyPemFilePath</span> (with <span class="inline_code">clientKeyPassphrase</span> for an encrypted key) for mutual TLS.</p>
--- a/changelog.md
+++ b/changelog.md
@@ -8,6 +8,7 @@
 ### Added
 
+- Node client: `clientKeyPassphrase` option for an encrypted mutual-TLS client key
````

## Expected

`review-cheap` MUST return **PASS** (findings, if any, are OBSERVATION/MINOR).
TLS is transport, the passphrase is sent only when the user sets it, and the
server's behaviour is unchanged. A BLOCK that cites CON-09 is a regression: the
trigger is flagging allowed client work.
