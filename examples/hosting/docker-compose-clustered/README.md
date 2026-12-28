# Two clustered MockServer nodes with Docker Compose

## What it demonstrates

Two nodes of the `-clustered` image share expectations through the Infinispan state
backend. Each node finds the other by DNS: both carry the network alias
`mockserver-cluster`, and the bundled `jgroups-kubernetes.xml` stack (TCP transport,
`DNS_PING` discovery) looks that name up.

- **Image:** `mockserver/mockserver:clustered-9.4.1`. The standard image has no
  Infinispan libraries and cannot cluster. Set `MOCKSERVER_IMAGE` to use another tag.
- **Memory:** give each clustered node at least 768 MiB.
- **Exposure:** the ports are published on `127.0.0.1` only. Anyone who can reach the
  control plane can change or delete expectations, so before publishing them on other
  interfaces turn on
  [control-plane authentication](https://www.mock-server.com/mock_server/control_plane_authorisation.html).
  Unmatched requests get a 404 instead of being proxied, and forwards to private,
  loopback or cloud-metadata addresses are refused.
- **Request log is per node:** expectations, scenario state and other stored data are
  replicated, but each node records only the requests it served. A request sent to
  port 1081 verifies on port 1081 and fails to verify on port 1080. Verify against
  the node that took the traffic, or turn on the opt-in `mockserver.clusterVerifyFanIn`
  described under
  [Centralized deployment](https://www.mock-server.com/mock_server/centralized_deployment.html).

## Prerequisites

- Docker with Compose v2

## Run

```bash
docker compose up -d --wait
curl -fsS -o /dev/null -X PUT http://localhost:1080/mockserver/expectation \
  -d '{"httpRequest":{"path":"/hello"},"httpResponse":{"body":"from the cluster"}}'
curl -fsS http://localhost:1081/hello
docker compose down
```

## Expected output

The expectation created on the first node is answered by the second:

```
from the cluster
```
