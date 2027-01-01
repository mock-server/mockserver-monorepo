---
name: terraform-tfvars
description: >
  Creates the terraform.tfvars file for the Buildkite build agent Terraform
  stack: which values it needs and where each comes from. The agent token is not
  one of them, because run.sh loads it from SSM. Use when users say "create tfvars", "set up
  terraform variables", "deploy buildkite agents", "configure buildkite token",
  or need to recreate the terraform.tfvars after a fresh checkout.

---

# Create terraform.tfvars for Buildkite Agents

The Terraform stack at `terraform/buildkite-agents/` deploys Buildkite build
agents to AWS. It requires a `terraform.tfvars` file holding an account ID and
an email address. This file is **gitignored and must NEVER be committed**.

## Prerequisites

- **AWS CLI** installed and **SSO session active** (`aws sso login --profile mockserver-build`)

## The Agent Token Is Not in This File

`terraform/buildkite-agents/run.sh` loads the Buildkite agent token itself: it reads the
SecureString `/buildkite/buildkite/agent-token` from SSM in `eu-west-2` and passes it to
Terraform as `TF_VAR_buildkite_agent_token`. Never write the token into `terraform.tfvars`,
never print it, and do not open it in a browser. The `terraform/buildkite-pipelines` stack
creates the token and publishes it to that parameter.

If `run.sh` cannot load it, check the AWS login (`aws sso login --profile mockserver-build`)
before anything else.

## Create terraform.tfvars

The file lives at `terraform/buildkite-agents/terraform.tfvars`. Create it
from the example template:

```bash
cp terraform/buildkite-agents/terraform.tfvars.example \
   terraform/buildkite-agents/terraform.tfvars
```

Then set `website_account_id` and `alert_email` in it. The example's `alert_email` is a
placeholder: applying it replaces the real address on the alert and budget notifications.
Take both values from the owner's own copy (see `docs/operations/local-secret-files.md`).

**CRITICAL COST REQUIREMENT:** Verify `min_size = 0` (MUST always be zero):
```bash
grep min_size terraform/buildkite-agents/terraform.tfvars
# Should show: min_size = 0
```

If `min_size` is not `0`, agents run 24/7 incurring unnecessary cost. The Lambda autoscaler handles all scaling based on queue depth — pre-created agents are never needed.

Minimal required change:

```hcl
# NEVER commit this file — it is gitignored.
# The agent token is not set here: run.sh loads it from SSM.

# AWS account ID of the mockserver-website account, from ~/mockserver-aws-ids.md.
# Never commit it; never print it in a session transcript.
website_account_id = "<WEBSITE_ACCOUNT_ID>"

# Where alerts and budget notices go. Never leave the example's placeholder here.
alert_email = "<ALERT_EMAIL>"
```

`website_account_id` is required (no default). Copy it from `~/mockserver-aws-ids.md`
without echoing it; if that file is missing, ask the user (see
`.opencode/rules/aws-ids-file.md`). It scopes the release agents' `sts:AssumeRole`
grant on `mockserver-release-website` in `build-secrets.tf`.

### Variable Reference

| Variable | Source of truth | Description |
|----------|-----------------|-------------|
| `buildkite_agent_token` | SSM, loaded by `run.sh` | Buildkite agent registration token (sensitive); never in `terraform.tfvars` |
| `alert_email` | `terraform.tfvars` | Address for alert and budget notifications |
| `region` | `variables.tf` / `terraform.tfvars` | AWS region for the agent stack |
| `instance_types` | `variables.tf` / `terraform.tfvars` | EC2 instance types (comma-separated) |
| `min_size` | `variables.tf` / `terraform.tfvars` | **CRITICAL: MUST be `0`** for scale-to-zero cost control — NEVER set to non-zero |
| `max_size` | `variables.tf` / `terraform.tfvars` | Maximum ASG size |
| `on_demand_percentage` | `variables.tf` / `terraform.tfvars` | Spot/On-Demand mix |
| `website_account_id` | `terraform.tfvars` (from `~/mockserver-aws-ids.md`) | mockserver-website account ID for the release role grant (required) |

Read current defaults from `terraform/buildkite-agents/variables.tf` and current
overrides from `terraform/buildkite-agents/terraform.tfvars.example`.

## Deploy

After creating `terraform.tfvars`, plan first. For an existing stack the plan must say
"No changes"; anything else means a value in the new file is wrong:

```bash
cd terraform/buildkite-agents
./run.sh plan
```

Apply only a plan the owner has approved (`./run.sh apply`).

The `run.sh` wrapper handles:
- AWS SSO authentication check (prompts to login if expired)
- Corporate TLS proxy (`AWS_CA_BUNDLE` from `NODE_EXTRA_CA_CERTS`)
- macOS pyexpat workaround (`DYLD_LIBRARY_PATH`)
- Loading the agent token from SSM
- `terraform init`, then `plan` or `apply`

Review the Terraform plan and type `yes` to confirm.

## Verification

After deployment, verify agents are working:

1. Check the ASG was created:
   ```bash
   cd terraform/buildkite-agents
   terraform output auto_scaling_group_name
   ```

2. Trigger a Buildkite build and confirm an agent picks it up

3. Check the Buildkite agents page for registered agents

## Security Reminders

- `terraform.tfvars` is gitignored via `terraform/**/*.tfvars` in `.gitignore`
- **NEVER** commit this file or include the token in commit messages
- **NEVER** log the token value in CI/CD output
- The token is marked `sensitive = true` in `variables.tf` — Terraform will
  redact it from plan/apply output
- If the token is compromised, Terraform replaces it. With the owner's approval of each plan:
  in `terraform/buildkite-pipelines`, `terraform apply -replace=buildkite_cluster_agent_token.agents`
  creates a new token, revokes the old one and rewrites the SSM parameter; then
  `./run.sh apply` here gives it to the agents. Never edit the SSM parameter by hand.
