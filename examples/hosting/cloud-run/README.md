# MockServer on Google Cloud Run

## What it demonstrates

`service.yaml` runs one MockServer instance that scales to zero when idle. MockServer
is ready in well under a second, so a cold start costs little.

- **State:** expectations live in memory and are lost when the instance scales to
  zero, so the service loads them at every start from a Secret Manager secret mounted
  as a file (`MOCKSERVER_INITIALIZATION_JSON_PATH`).
- **Readiness:** the startup probe waits for `GET /mockserver/ready`, which answers
  `200` only after the initializer has loaded. The liveness probe uses the
  configurable `GET` liveness path.
- **Ingress and access:** `internal` keeps the service off the public internet, and
  Cloud Run also checks IAM on every request: a caller needs `roles/run.invoker` on
  the service and must send a Google identity token. Do not grant the invoker role to
  `allUsers`, which would let anyone change the expectations through `/mockserver/*`.
- **Scaling:** keep `maxScale` at 1. Requests to a second instance would see none of
  the expectations or recorded requests of the first.

## Prerequisites

- A Google Cloud project with Cloud Run and Secret Manager enabled, and `gcloud`
- `initializerJson.json`: a JSON array of expectations, the same format as
  `PUT /mockserver/expectation`, for example
  `[{"httpRequest":{"path":"/hello"},"httpResponse":{"body":"hello"}}]`
- The service's runtime service account needs `roles/secretmanager.secretAccessor`
  on the secret

## Run

```bash
gcloud secrets create mockserver-expectations --data-file=initializerJson.json
gcloud run services replace service.yaml --region <region>
gcloud run services describe mockserver --region <region> --format 'value(status.conditions[0].status)'
```

## Expected output

```
True
```

From inside the VPC, as a caller with `roles/run.invoker`, this prints `hello`:

```bash
curl -fsS -H "Authorization: Bearer $(gcloud auth print-identity-token)" <service URL>/hello
```
