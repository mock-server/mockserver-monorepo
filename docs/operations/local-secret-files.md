# Local Secret Files — New Laptop Checklist

## TL;DR

A small set of files and logins hold secrets or private identifiers but are
**never committed** — `.gitignore` or repo convention keeps them out. They
live only on the owner's laptop, in AWS Secrets Manager, or with a provider
(GitHub, Docker Hub, Snyk). None of them can be recovered from the git
history, so losing the laptop without a backup means rebuilding each one from
its source: AWS console/CLI, Buildkite, GitHub, a package registry, or the
corporate IT team.

Keep a current copy of each in a secure vault or password manager. This page
lists every such file or login found by searching the scripts, Terraform,
Buildkite, release, and docs folders for files or credentials they read that
are not committed, in the rough order a new laptop needs them, says what
breaks without it, and how to rebuild it from nothing.

## Files at a glance

| Order | File / login | Holds | Rebuild source |
|---|---|---|---|
| 1 | `~/.tesco-ca/ca-bundle-with-tesco.pem` | Combined system + corporate root CA bundle | Rebuilt from the corporate IT-issued root CA plus system roots |
| 2 | `~/mockserver-aws-ids.md` | AWS account IDs, SSO portal URLs, identity store IDs, resource identifiers | Written by hand from the AWS console/CLI, after first finding the SSO portal URL |
| 3 | AWS SSO session (`~/.aws/config`, `~/.aws/sso/cache/*`) | SSO profile config (includes the account ID as `sso_account_id` — a private identifier) + short-lived session tokens | `aws configure sso` + `aws sso login` |
| 4 | GitHub login (SSH key or HTTPS credential helper; `gh auth login`) | Git push access to `master`; the `gh` CLI session the review/PR skills use | `brew install gh && gh auth login`, or add an SSH key in GitHub settings |
| 5 | `~/.config/bk.yaml` (+ macOS keychain) | `bk` CLI OAuth session for the Buildkite org | `bk auth login` + `bk auth switch mockserver` |
| 6 | repo-root `.bk.yaml` | Buildkite CLI config, local only (gitignored) | Same as above; not vaulted |
| 7 | `~/.npmrc` | Corporate CA trust (`cafile=`) for npm and the UI's Maven build step | Recreated from the corporate CA bundle; holds no registry token in normal use |
| 8 | `terraform/buildkite-agents/terraform.tfvars` | `website_account_id`, `alert_email` (private identifiers); the Buildkite agent token is **not** stored here | Copied from `terraform.tfvars.example`, then both identifiers filled in; token sourced live from AWS SSM |
| 9 | `terraform/website/terraform.tfvars` | Route 53 zone ID, ACM cert ARN, cross-account role ARNs, MCP DNS public key | Rebuilt from the `mockserver-release/website-tfvars` Secrets Manager secret |
| — | `mockserver-release/website-tfvars` (Secrets Manager, not a local file) | Same values as above, used by the release pipeline | Rebuilt value-by-value from AWS if the vault copy is lost; recreated with `create-secret` if the secret itself is gone |
| — | `TF_VAR_role_external_id` (env var at apply time, never a file) | ExternalId for the website cross-account role trust policy | `external_id` key of the `mockserver-release/website-role` secret |
| 10 | `docker_build/maven/corporate-root-ca.pem` | Corporate root CA for the local Maven CI Docker image build | Copied from the IT-issued cert; empty placeholder otherwise |
| 11 | Docker Hub login (`~/.docker/config.json` via `docker login --username mockserver`) | Local Docker Hub push access | `docker login --username mockserver` |
| 12 | Snyk CLI session (`snyk auth`) | Local Snyk scanning session | `snyk auth` |
| 13 | `mockserver/mockserver-maven-plugin/.mvn/jvm.config` | Local-only JVM flags for a manual Maven Central upload (IPv4 + truststore path) | Created fresh each time per `release-process.md`; not a long-lived secret |
| — | `terraform/ses-email-forwarding/terraform.tfvars` | Optional SES overrides | **Not needed on a new laptop**: the live domains are committed defaults in `variables.tf`; never set `additional_domains` to fewer domains (see below) |

## Rationale

Account-specific values are kept out of the repo because they are either
secrets (tokens, keys) or private infrastructure identifiers (account IDs,
ARNs, zone IDs, email addresses) that would otherwise leak into a public,
open-source history. Each value instead lives in exactly one authoritative
place — the AWS console, a Secrets Manager secret, a provider's own login, or
(for SES) the committed Terraform default — and every local file is a
disposable, rebuildable copy of that authority. That is why most rows below
end in "rebuild from AWS/Buildkite/GitHub/registry", not "restore from backup
only," and why one row (SES) is the opposite: rebuilding it from its example
would destroy the live values.

## Detailed behaviour

### `~/.tesco-ca/ca-bundle-with-tesco.pem`

**What it's for:** the combined system-root + corporate-root CA bundle that
every toolchain (`npm`, Node, Python/pip, Ruby/bundler, Rust/cargo, Go,
AWS CLI/Terraform, k3d/containerd) is pointed at behind a corporate
TLS-inspecting proxy — see the full table in
[docs/operations/build-system.md](build-system.md).

**What reads it:** whichever toolchain's env var points at it
(`NODE_EXTRA_CA_CERTS`, `PIP_CERT`/`REQUESTS_CA_BUNDLE`/`SSL_CERT_FILE`,
`CARGO_HTTP_CAINFO`, `AWS_CA_BUNDLE`, `LOCAL_DOCKER_CA_BUNDLE`,
`K3D_LOCAL_CA_BUNDLE`, `MOCKSERVER_LOCAL_CA_BUNDLE`, `BUNDLE_SSL_CA_CERT`,
`GIT_SSL_CAINFO`), all set only in the owner's shell profile (`~/.zshrc`),
never in a repo or pipeline file.

**Keep a copy in a secure vault or password manager**, or simply keep the
corporate root CA certificate there — rebuilding is one command.

**Rebuild from nothing:** get the corporate root CA certificate from IT, then
combine it with the system roots using
[docs/operations/build-system.md](build-system.md)'s exact command:
```bash
mkdir -p ~/.tesco-ca
cat "$(python3 -m certifi 2>/dev/null || echo /etc/ssl/cert.pem)" <your-corporate-root-ca.pem> \
  > ~/.tesco-ca/ca-bundle-with-tesco.pem
```
Then add the per-toolchain `export` lines from that doc's table to
`~/.zshrc` — the bundle does nothing until each toolchain's env var points
at it.

**What breaks without it:** every host toolchain download behind the proxy
fails TLS verification; building MockServer's own Docker images additionally
needs `docker/ensure-ca-bundle.sh` to stage it into the build context — both
paths no-op harmlessly when the bundle and its env vars are absent, so CI is
unaffected.

### `~/mockserver-aws-ids.md`

**What it's for:** account IDs, SSO start URLs and identity store IDs, VPC
and resource identifiers (subnet, security group, Lambda, Route 53, ACM,
CloudFront, SSM paths, Secrets Manager names) that scripts and docs refer to
by name instead of hard-coding — the full list is in
[.opencode/rules/aws-ids-file.md](../../.opencode/rules/aws-ids-file.md)'s
"What the File Contains" section.

**What reads it:** the owner, by hand, when following a doc step that says
"see `~/mockserver-aws-ids.md`" (`docs/infrastructure/aws-infrastructure.md`,
`docs/operations/website.md`, `terraform/README.md`, the `terraform-tfvars`
and `project-health` skills). `.opencode/rules/aws-ids-file.md` requires
agents to check the file exists before any AWS operation, and never to
reconstruct it by querying AWS or hard-code an identifier into the repo if
it's missing.

**Keep a copy in a secure vault or password manager.**

**Rebuild from nothing:** there is no script for this — write it by hand.
Sign in to the AWS root/IAM console first to find the **AWS access portal
URL** under IAM Identity Center → Settings; that URL is what `aws configure
sso` needs, so it has to come before the SSO profiles below, not from them.
From there, use the console (Account settings, IAM Identity Center, VPC, S3,
CloudFront, Route 53, ACM, SSM, Secrets Manager) across both accounts in
AGENTS.md's AWS Accounts table (`mockserver-build`, `mockserver-website`) to
fill in the rest of the list the rule names. Format: plain Markdown,
freeform. Permissions: owner-readable only (`chmod 600`).

**What breaks without it:** the rule's guard fails closed — any AWS-touching
agent task stops and asks the owner to restore the file rather than
improvising an account ID.

### AWS SSO session (`~/.aws/config`, `~/.aws/sso/cache/*`)

Not a secret to vault as a whole — SSO session tokens are short-lived. But
the profile config `aws configure sso` writes to `~/.aws/config` does hold a
private identifier, `sso_account_id`, once set up, so treat that file as
account-specific, not just boilerplate. Rebuild per AGENTS.md's "AWS
Prerequisites": `aws configure sso --profile mockserver-build` (SSO region
`eu-west-2`) and `--profile mockserver-website` (SSO region `eu-west-2`,
default region `us-east-1`) — using the portal URL from
`~/mockserver-aws-ids.md` — then `aws sso login --profile <name>`.

### GitHub login

**What it's for:** pushing to `master` (the trunk-based workflow in
AGENTS.md) and everything the `gh` CLI does — opening/reviewing PRs, reading
checks, and the automation in `.opencode/rules/commit-workflow.md` and the
`pr-monitor`, `dependabot-snyk-pr-management`, `project-health`, `pr-review`,
`issue-review`, and `build-monitor` skills.

**What reads it:** `git push`/`git pull` (SSH key or HTTPS credential
helper) and the `gh` CLI (its own stored session).

**Not a file to vault** — recreate the session, don't restore a copy:
```bash
brew install gh
gh auth login   # or upload a new SSH key in GitHub account settings
gh auth status
```
Confirm with a non-destructive check such as `git push --dry-run origin
master` or `gh auth status`.

**What breaks without it:** no commit can reach `master`; every `gh`-based
skill and the commit workflow's PR/CI steps fail.

### `~/.config/bk.yaml` and the macOS keychain entry for `bk`

**What it's for:** the Buildkite CLI's authenticated session, which alone has
the `read_build_logs` scope needed to fetch job logs (the Secrets Manager API
tokens deliberately lack it).

**What reads it:** the `bk` CLI (`bk api`, `bk build`, `bk auth token`, …),
used throughout AGENTS.md and `docs/infrastructure/ci-cd.md` for reading
Buildkite builds and logs.

**Not a file to restore from a vault copy** — it is an OAuth session, not a
static secret; rebuild, don't back up.
```bash
brew tap buildkite/buildkite && brew install buildkite/buildkite/bk
bk auth login       # opens a browser for OAuth login
bk auth switch mockserver
bk auth status       # verify
```

**What breaks without it:** `bk` commands fail; build-log reads must fall
back to asking the owner to run `bk auth login`, since the flow needs an
interactive TTY and cannot be done by an agent.

### repo-root `.bk.yaml`

A second, gitignored Buildkite CLI config file at the repo root (distinct
from `~/.config/bk.yaml`). Not a secret to vault; it is recreated the same
way, by authenticating `bk` again, if ever missing.

### `~/.npmrc`

**What it's for:** behind a corporate TLS-inspecting proxy, trusting the
corporate root CA for npm — both direct npm use and the
`mockserver-netty` Maven module's `build-ui` step (the bundled Node picks up
the same user-level `~/.npmrc`).

**What reads it:** npm itself (always reads the user's `~/.npmrc`); indirectly,
`frontend-maven-plugin` during `mvn` builds of `mockserver-netty`.

**Keep a copy in a secure vault or password manager** if it ever carries a
registry auth token; in MockServer's own normal (non-proxy) use it typically
holds nothing secret at all, and behind a proxy it holds only the `cafile=`
line below — never commit a `cafile`/`strict-ssl`/proxy setting into a
tracked `.npmrc`.

**Rebuild from nothing:**
```
cafile=/Users/<you>/.tesco-ca/ca-bundle-with-tesco.pem
```
Full per-toolchain table:
[docs/operations/build-system.md → Local Development Behind a Corporate
TLS-Inspection Proxy](build-system.md#local-development-behind-a-corporate-tls-inspection-proxy).

**What breaks without it:** behind a proxy, npm installs and the UI's Maven
build step fail with `certificate verify failed` / TLS errors; off-proxy,
nothing breaks.

### `terraform/buildkite-agents/terraform.tfvars`

**What it's for:** per-environment overrides for the build-agent Terraform
stack — instance types, scaling limits, `website_account_id` (scopes the
release agents' cross-account role), and `alert_email` (the SNS/cost-budget
alert address).

**What reads it:** `terraform/buildkite-agents/run.sh` (the apply wrapper)
and Terraform itself.

**Keep a copy in a secure vault or password manager** — it holds two private
identifiers, `website_account_id` and `alert_email`, even though it must
never hold the Buildkite token (below).

**Rebuild from nothing:**
1. `cp terraform/buildkite-agents/terraform.tfvars.example terraform/buildkite-agents/terraform.tfvars`
2. Set `website_account_id` from `~/mockserver-aws-ids.md`.
3. Set `alert_email` to the **current** subscriber — look it up in the SNS
   console of the build account, eu-west-2 (topic `buildkite-mockserver-alerts`,
   Subscriptions tab), in AWS Budgets or in the vault copy.
   Leaving the example's placeholder address in place and applying would
   silently replace the real SNS alert subscription
   (`terraform/buildkite-agents/monitoring.tf`) and the cost-budget
   subscriber (`budgets.tf`) with that placeholder, so infrastructure and
   cost alerts stop arriving with no error.
4. Confirm `min_size = 0` everywhere (required; see AGENTS.md's Critical Cost
   Requirement).
5. **Do not** put the Buildkite agent token in this file. `run.sh` sources it
   live as `TF_VAR_buildkite_agent_token` from AWS SSM Parameter Store
   (`/buildkite/buildkite/agent-token`, region **`eu-west-2`** — matching
   `run.sh`'s `AWS_REGION`, not `us-east-1`), so nothing token-shaped ever
   touches disk.
6. Run `./run.sh plan` and confirm it reports **No changes** before applying
   anything. Any diff means a value copied from the example still differs
   from the live configuration.

Full variable reference: `terraform/buildkite-agents/variables.tf` and
[aws-infrastructure.md](../infrastructure/aws-infrastructure.md); the
`terraform-tfvars` skill walks through creating the file.

**What breaks without it:** `terraform plan`/`apply` for the agent stack
fails on the missing required variable; no build agents can be deployed or
resized. A plan applied with the example's placeholder `alert_email` silently
disconnects real alerting, as above.

### `terraform/website/terraform.tfvars`

**What it's for:** the website Terraform stack's account-specific values —
Route 53 zone ID, ACM certificate ARN, the two cross-account role ARNs, and
the MCP registry DNS public key.

**What reads it:** `terraform/website/` Terraform runs triggered manually
(the release pipeline instead reads the Secrets Manager secret below and
passes `TF_VAR_*` directly, without writing this file).

**Keep a copy in a secure vault or password manager** — if this file was
created before it became gitignored, a later `git pull` removes it from the
checkout; re-create it from the secret (below) if that happens.

**Rebuild from nothing:** two paths, both in
[docs/operations/website.md → Terraform Variables](website.md#terraform-variables-terraformwebsite):

- If the `mockserver-release/website-tfvars` Secrets Manager secret still
  exists, run the `aws secretsmanager get-secret-value` + `jq` command in
  that doc to regenerate the file directly — no manual value-hunting needed.
- If that secret is also lost, rebuild each value from AWS using the lookup
  commands in that doc's "Rebuilding the account values from scratch" table
  (Route 53 console, ACM console in `us-east-1`, IAM role trust policies).

Format: HCL key/value pairs matching `terraform.tfvars.example`. Permissions:
owner-readable only.

**A manual `plan`/`apply` also needs `TF_VAR_role_external_id`** — the
`external_id` key of the separate `mockserver-release/website-role` secret
(build account, `eu-west-2`). It is never written into this tfvars file or
into `website-tfvars`. Without it, `var.role_external_id` is empty and
`cross-account-role.tf` **silently drops** the `sts:ExternalId` condition
from the `mockserver-release-website` trust policy — the apply succeeds and
removes a security control with no warning. So **before any apply**, set it:

```bash
export TF_VAR_role_external_id="$(aws secretsmanager get-secret-value \
  --profile mockserver-build --region eu-west-2 \
  --secret-id mockserver-release/website-role \
  --query SecretString --output text | jq -r '.external_id // empty')"
[ -n "$TF_VAR_role_external_id" ] || echo "ExternalId not loaded; do not plan or apply"
```

Then run `terraform plan` and confirm **No changes**, the trust policy included. See
[docs/operations/website.md → Cross-Account Role ExternalId](website.md#cross-account-role-externalid).

**What breaks without it:** manual `terraform plan`/`apply` against the
website stack cannot run; the release pipeline is unaffected since it reads
the Secrets Manager secret instead.

### `mockserver-release/website-tfvars` (Secrets Manager secret, not a local file)

Included here because it is the release pipeline's equivalent of the file
above and the line of last resort if the local copy is lost. It must be
exactly one JSON object of non-empty strings with the keys listed in
[docs/operations/website.md](website.md#terraform-variables-terraformwebsite)
(`domain` is the only optional one).

**If the secret still exists**, update it with `aws secretsmanager
put-secret-value --profile mockserver-build --region eu-west-2 --secret-id
mockserver-release/website-tfvars --secret-string file://<json-file>`,
writing the JSON to a `0600` file under the gitignored `.tmp/` first and
deleting it afterwards.

**If the secret resource itself is gone** — [docs/operations/website.md](website.md)
says it "is created out of band" — either `aws secretsmanager create-secret
--profile mockserver-build --region eu-west-2 --name mockserver-release/website-tfvars --secret-string
file://<json-file>`, or, within the deletion recovery window, `aws
secretsmanager restore-secret --profile mockserver-build --region eu-west-2
--secret-id mockserver-release/website-tfvars`.

Keep a copy of its JSON in a secure vault or password manager alongside the
local `terraform.tfvars`.

### `docker_build/maven/corporate-root-ca.pem`

**What it's for:** letting the local Maven CI Docker image build trust a
corporate TLS-inspection proxy — see
[docs/infrastructure/docker.md → Corporate CA Certificate](../infrastructure/docker.md).

**What reads it:** the `docker_build/maven/Dockerfile` build, which injects
it into the OS and Java truststores when the file has content.

**Keep a copy in a secure vault or password manager** if behind a proxy.

**Rebuild from nothing:** `cp /path/to/your/corporate-root-ca.pem
docker_build/maven/corporate-root-ca.pem`, or copy the committed
`corporate-root-ca.pem.example` placeholder (empty) when not behind a proxy —
the Dockerfile detects the empty file and skips certificate injection, which
is also what CI does.

**What breaks without it:** off-proxy, nothing — CI uses the same empty
placeholder. Behind a proxy without it, the local Maven CI image build fails
to fetch dependencies with a TLS trust error.

### Docker Hub login (`docker login --username mockserver`)

**What it's for:** local pushes of MockServer's own Docker images, per the
`docker-build-push` skill. Stored in `~/.docker/config.json` (via the
platform credential store).

**What reads it:** `docker push`/`docker build --push` run locally.

**Not a file to vault** — it is a login, not a static secret; re-run `docker
login --username mockserver` when needed.

**What breaks without it:** local pushes fail with `denied: requested access
to the resource is denied`.

### Snyk CLI session (`snyk auth`)

**What it's for:** local Snyk vulnerability scans, per
[docs/operations/snyk-security.md](snyk-security.md).

**What reads it:** the local `snyk` CLI.

**Not a file to vault** — re-run `snyk auth` (opens a browser) when the
session expires.

**What breaks without it:** local `snyk test`/`snyk monitor` runs fail to
authenticate; CI's Snyk integration is unaffected.

### `mockserver/mockserver-maven-plugin/.mvn/jvm.config` (local Central upload only)

**What it's for:** a one-off, untracked override used only when uploading the
Maven plugin to Central **from a laptop** instead of CI — it forces IPv4 (the
upload otherwise tries Sonatype's IPv6 address, which Docker Desktop cannot
route) and, behind a corporate TLS-inspecting proxy, points the JVM at a
local truststore.

**What reads it:** the release Maven container image, not the host's `mvnw`
— `scripts/release/components/maven-plugin.sh` runs `mvn` for this step
inside that container with the recovery worktree mounted at `/build`, so the
truststore path must be the **container** path, `/build/.tmp/local-truststore.jks`
— a host path fails with the same PKIX error this file exists to fix.

**Not something to keep in a vault** — it is disposable scratch, recreated
each time it's needed, per
[docs/operations/release-process.md](release-process.md) (the "Run on a
laptop…" paragraph for the maven-plugin recovery path). It lives in the
**recovery worktree**, not the main checkout — `<recovery-worktree>/mockserver/mockserver-maven-plugin/.mvn/jvm.config`.
Contents: `-Djava.net.preferIPv4Stack=true`, plus (only behind a proxy)
`-Djavax.net.ssl.trustStore=/build/.tmp/local-truststore.jks
-Djavax.net.ssl.trustStorePassword=changeit`, pointing at a truststore built
on the host at `<recovery-worktree>/.tmp/local-truststore.jks` by copying
`$JAVA_HOME/lib/security/cacerts` from the release Maven image (the `maven`
stage in `scripts/release/images/Dockerfile`) and importing the corporate
root CA with `keytool -importcert -alias local-ca -file <ca.pem> -keystore
.tmp/local-truststore.jks -storepass changeit -noprompt`.

**What breaks without it:** the local upload path fails with "Network is
unreachable" or a PKIX path-building error; it does not affect the normal
CI-driven release.

### `terraform/ses-email-forwarding/terraform.tfvars` — not needed on a new laptop

This file is gitignored and has its own `run.sh`, but **skip it on a new
laptop**: `terraform/ses-email-forwarding/variables.tf`'s `additional_domains`
variable carries the live second domain as its committed **default**,
specifically so that a gitignored tfvars file can never be the only place it
lives. Copying the example as it is keeps that default, because the example
leaves the line commented out. The danger is **setting** `additional_domains`
to fewer domains, in a tfvars file or with `-var`: the next apply then
**destroys** every resource for the missing domain (its SES identity, DKIM
CNAMEs, MX and DMARC record), and verifying it again can take up to 72 hours.
If you need a local override for another variable, leave `additional_domains`
commented out.

## Release TOTP factor (not a file)

The release pipeline also depends on a device-held TOTP authenticator
enrolment (issuer "MockServer Release"), seeded from the
`mockserver-release/totp-seed` Secrets Manager secret. It is not a local
file, so there is nothing to vault here beyond the seed itself — see
[docs/operations/release-process.md → Manual gate 1](release-process.md)
for how to rotate it if the enrolment is lost.

## Unconfirmed

- The exact system CA bundle path on a fresh macOS install is resolved by
  `python3 -m certifi`, falling back to `/etc/ssl/cert.pem` — neither path is
  read or validated by any script in this repo, so treat it as a starting
  point, not a verified constant.
- Whether `~/.config/bk.yaml` itself contains a readable token or only
  non-secret state (org selection), with the real credential solely in the
  macOS keychain, is not confirmed from the code.
