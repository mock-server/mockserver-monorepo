# TLS fixtures for the client TLS live tests

Each client has a live test of its HTTP control plane against a real TLS MockServer: the server is
trusted through a configured CA, mutual TLS with a client certificate, and the client's option to skip
verification, where the client has one. These files are the CA and certificates those tests and servers
use.

| File | Used by | What it is |
|---|---|---|
| `ca.pem`, `ca-key-pkcs8.pem` | both servers | MockServer's CA (`certificateAuthorityCertificate` / `certificateAuthorityPrivateKey`); MockServer signs its own certificate with it |
| `ca.pem` | clients, mTLS server | The CA a client trusts; the mTLS server also trusts client certificates it signed (`tlsMutualAuthenticationCertificateChain`) |
| `leaf-cert.pem`, `leaf-key.pem` | clients | The client certificate and PKCS#8 key for mutual TLS, signed by `ca.pem` |
| `other-ca.pem` | clients | An unrelated CA, which must not validate the server |

They are copies of `mockserver/mockserver-netty/src/test/resources/org/mockserver/netty/integration/tls/`:
`ca.pem`, `ca-key-pkcs8.pem`, `leaf-cert.pem` and `leaf-key.pem` from that directory, and `other-ca.pem`
from its `separateca/ca.pem`. Refresh them whenever those certificates are regenerated.

**The private keys here are public.** They are committed to a public repository, so this is
test-only material: never trust `ca.pem` or `other-ca.pem`, or use any of these keys, outside tests.

| Certificate | Expires |
|---|---|
| `leaf-cert.pem` | 2031-05-01 |
| `ca.pem`, `other-ca.pem` | 2036-08-12 |

The `renew-test-certs` skill lists this directory, with the netty originals and the Node and Python
`fixtures/mtls/` copies, so a renewal refreshes every copy.

## The two servers

```mermaid
flowchart LR
  C["client TLS live test"] -->|"MOCKSERVER_TLS_URL"| T["MockServer\nCA = ca.pem\nclient certificate optional"]
  C -->|"MOCKSERVER_MTLS_URL"| M["MockServer\nCA = ca.pem\nclient certificate signed by ca.pem required"]
```

In CI, `.buildkite/scripts/with-tls-mockservers.sh` starts both beside each client step's plain
server and exports the two URLs. Every client integration step also sets `MOCKSERVER_REQUIRE_SERVER=true`,
so a missing URL fails the test instead of skipping it.

To run the tests locally, start both servers from a MockServer jar, from the repository root:

```bash
JAR=mockserver/mockserver-netty/target/mockserver-netty-*-jar-with-dependencies.jar
TLS=test-fixtures/tls
COMMON="-Dmockserver.certificateAuthorityCertificate=$TLS/ca.pem -Dmockserver.certificateAuthorityPrivateKey=$TLS/ca-key-pkcs8.pem"
java $COMMON -jar $JAR -serverPort 18443 &
java $COMMON -Dmockserver.tlsMutualAuthenticationRequired=true \
  -Dmockserver.tlsMutualAuthenticationCertificateChain=$TLS/ca.pem -jar $JAR -serverPort 18444 &
export MOCKSERVER_TLS_URL=https://localhost:18443 MOCKSERVER_MTLS_URL=https://localhost:18444
```

A client test run in a container reaches them as `host.docker.internal`; add that name with
`-Dmockserver.sslSubjectAlternativeNameDomains=localhost,host.docker.internal`.
