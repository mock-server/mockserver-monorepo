# MockServer on Azure Container Apps

## What it demonstrates

`containerapp.yaml` runs one MockServer replica that scales to zero when idle.

- **Readiness:** the startup and readiness probes use `GET /mockserver/ready`, which
  answers `200` once startup initializers have loaded; liveness uses the configurable
  `GET` liveness path.
- **State:** expectations are in memory and are lost when the app scales to zero.
  Create them from your test set-up, or mount an initializer file from an Azure Files
  volume and set `MOCKSERVER_INITIALIZATION_JSON_PATH` to it.
- **Scaling:** keep `maxReplicas` at 1. A second replica would see none of the
  expectations or recorded requests of the first.
- **Ingress:** `external: false` keeps the app inside its environment. Do not expose
  the control plane publicly without control-plane authentication.

## Prerequisites

- An Azure Container Apps environment and the Azure CLI with the `containerapp` extension
- Replace the placeholders in `managedEnvironmentId`

## Run

```bash
az containerapp create --name mockserver --resource-group <group> --yaml containerapp.yaml
az containerapp show --name mockserver --resource-group <group> --query properties.runningStatus
```

## Expected output

```
"Running"
```
