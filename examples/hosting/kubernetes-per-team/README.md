# One MockServer per team on Kubernetes

## What it demonstrates

The simplest safe way to share MockServer across a department: one small Helm
release per team namespace. Each team gets its own expectations and request log, so
one team's `reset`, or a full expectation store, cannot affect another team.

`values-team.yaml` sets a ClusterIP Service, a 512Mi memory limit, the Pod Security
"restricted" profile (`restrictedSecurityContext`), a NetworkPolicy that admits only
the team's own namespace and the `monitoring` namespace, metrics, and no proxying of
unmatched requests or forwarding to private addresses. Change the
`monitoring` label to the namespace your Prometheus runs in, or remove it.

## Prerequisites

- A Kubernetes cluster, `kubectl` and Helm 3.8 or later
- Optionally, label each team namespace so Kubernetes enforces the restricted profile:
  `kubectl label namespace team-a pod-security.kubernetes.io/enforce=restricted`

## Run

`restrictedSecurityContext`, `networkPolicy` and `prometheusRule` are new in the chart
release after 9.4.1. Chart 9.4.1 and earlier ignore them without an error, so the <!-- version-ref:keep -->
release would run without the restricted profile or the NetworkPolicy. Until that chart
is published, install from a checkout of this repository (run from the repository root):

```bash
for team in team-a team-b team-c; do
  helm upgrade --install mockserver ./helm/mockserver \
    --namespace "$team" --create-namespace \
    -f examples/hosting/kubernetes-per-team/values-team.yaml --wait
done
helm test mockserver --namespace team-a
```

Once it is published, install the published chart instead, giving that release (or a
later one) as `--version`:
`helm upgrade --install mockserver oci://ghcr.io/mock-server/charts/mockserver --version <chart-version> ...`

Each team then uses `http://mockserver.<team>.svc.cluster.local:1080`.

## Expected output

```
TEST SUITE:     mockserver-service-test
Phase:          Succeeded
```
