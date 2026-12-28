# Prometheus alerts for MockServer

## What it demonstrates

`mockserver-alerts.yaml` is a Prometheus rules file with alerts for a MockServer
that runs with `mockserver.metricsEnabled=true`:

| Alert | Fires when |
|---|---|
| `MockServerDown` | the metrics endpoint cannot be scraped for 5 minutes |
| `MockServerReplicasUnavailable` | a Kubernetes Deployment has fewer ready pods than desired (kube-state-metrics) |
| `MockServerHeapNearLimit` | heap use stays above 90% of its cap for 15 minutes |
| `MockServerDroppingLogEvents` | requests are served but not recorded |
| `MockServerEvictingLogEntries` | the request log is full and old entries are evicted |
| `MockServerEvictingExpectations` | expectations are evicted to stay within `maxExpectationsSizeInBytes` |
| `MockServerForwardErrors` | more than 5% of forwarded requests to an upstream return 5xx |
| `MockServerClusterMembersMissing` | a clustered node sees fewer members than there are running nodes |

On Kubernetes with the Prometheus Operator, set `prometheusRule.enabled=true` in the
Helm chart instead; it renders the same alerts scoped to the release. What to do when
each alert fires: [docs/code/metrics.md → Alert rules and runbook](../../docs/code/metrics.md#alert-rules-and-runbook).

## Prerequisites

- Prometheus scraping `/mockserver/metrics` from a MockServer started with
  `mockserver.metricsEnabled=true` (or `MOCKSERVER_METRICS_ENABLED=true`)
- `promtool` (ships with Prometheus) to check the file

## Run

Change `job="mockserver"` to your scrape job, add the file to `rule_files` in
`prometheus.yml`, and check it:

```bash
promtool check rules mockserver-alerts.yaml
```

## Expected output

```
Checking mockserver-alerts.yaml
  SUCCESS: 8 rules found
```
