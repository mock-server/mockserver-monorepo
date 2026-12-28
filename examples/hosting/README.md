# Hosting MockServer for a team or a department

Recipes for running MockServer as a long-lived service on common platforms. Every
image tag and property in them is real; CI parses every file and checks the image
tags (`.buildkite/scripts/steps/hosting-validate.sh`).

| Folder | Platform | What it shows |
|--------|----------|---------------|
| [`kubernetes-per-team/`](kubernetes-per-team/) | Kubernetes (Helm) | One release per team namespace, restricted Pod Security profile, NetworkPolicy |
| [`docker-compose-clustered/`](docker-compose-clustered/) | Docker Compose | Two clustered nodes sharing expectations |
| [`systemd/`](systemd/) | Linux VM | The executable jar as a hardened systemd service |
| [`ecs/`](ecs/) | Amazon ECS (Fargate) | Task definition with a health check that works on the shell-less image |
| [`cloud-run/`](cloud-run/) | Google Cloud Run | Scale to zero, expectations loaded from a secret at every start |
| [`azure-container-apps/`](azure-container-apps/) | Azure Container Apps | Scale to zero with readiness and liveness probes |

Alerts for any of them: [`../prometheus/`](../prometheus/).

**Which to choose.** For several teams, give each team its own small instance (one
release per namespace, or one task or service per team): isolation between teams on
one shared instance is cooperative only. MockServer is ready in under a second and
idles at about 180 MiB, so per-team instances and scale to zero are cheap. Use the
clustered image only when one instance must survive a node loss.

**Forwarding to an internal service.** Every recipe sets
`forwardProxyBlockPrivateNetworks`, which refuses forwards to private addresses even
when the host is listed in `forwardProxyAllowedHosts`. If a mock must forward to an
internal upstream, remove that setting, then either list every permitted target in
`forwardProxyAllowedHosts` (every other host is then refused) or refuse the cloud
metadata and link-local ranges with `forwardProxyDeniedHosts`, for example
`169.254.0.0/16,fd00:ec2::254`.
