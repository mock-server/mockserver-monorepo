# AWS SES Email Forwarding

## Overview

All email to any address at `mock-server.com` is forwarded to `jamesdbloom@gmail.com` via AWS SES inbound email handling. This replaces the previous Google Workspace mailbox and provides a fully AWS-native, Terraform-managed catch-all forwarder.

The infrastructure runs in the `mockserver-website` AWS account (`us-east-1`), using the existing `mock-server.com` Route 53 hosted zone.

## Architecture

```mermaid
flowchart TB
    SENDER["External Sender"] -->|"email to *@mock-server.com"| MX["MX: inbound-smtp.us-east-1.amazonaws.com"]

    subgraph "AWS us-east-1 (mockserver-website account)"
        MX --> SES_IN["SES Inbound\nReceipt Rule Set"]
        SES_IN -->|"1. S3 action"| S3["S3 Bucket\nRaw email storage\n30-day lifecycle"]
        SES_IN -->|"2. Lambda action (async)"| LAMBDA["Lambda\nEmail Forwarder\nNode.js 24"]
        LAMBDA -->|"GetObject"| S3
        LAMBDA -->|"SendRawEmail"| SES_OUT["SES Outbound"]
        LAMBDA -->|logs| CW["CloudWatch Logs\n30-day retention"]
        IAM["IAM Role"] -->|"s3:GetObject\nses:SendRawEmail\nlogs:*"| LAMBDA
    end

    subgraph "Route 53 (mock-server.com)"
        R_MX["MX record"]
        R_TXT["_amazonses TXT"]
        R_DKIM["3x DKIM CNAME"]
        R_DMARC["_dmarc TXT"]
    end

    SES_OUT -->|forwarded email| GMAIL["jamesdbloom@gmail.com"]
```

## Email Flow

```mermaid
sequenceDiagram
    participant Sender
    participant DNS as Route 53
    participant SES as SES Inbound
    participant S3
    participant Lambda
    participant SES_Out as SES Outbound
    participant Gmail

    Sender->>DNS: MX lookup for mock-server.com
    DNS-->>Sender: 10 inbound-smtp.us-east-1.amazonaws.com
    Sender->>SES: SMTP delivery
    SES->>SES: Spam, virus and DMARC checks (reported, not enforced)
    SES->>S3: Store raw email (incoming/<messageId>)
    SES->>Lambda: Invoke (async, Event type)
    Lambda->>S3: GetObject (read raw email)
    Lambda->>Lambda: Act on the SES verdicts (drop, tag the subject, or forward)
    Lambda->>Lambda: Rewrite From header, set Reply-To, strip DKIM/Return-Path
    Lambda->>SES_Out: SendRawEmail to jamesdbloom@gmail.com
    SES_Out->>Gmail: Deliver forwarded email
```

## Resource Inventory

### SES

| Resource | Details |
|----------|---------|
| Domain identity | `mock-server.com` (verified via DNS TXT record) |
| DKIM | 3 CNAME records for DKIM signing |
| Email identity | `jamesdbloom@gmail.com` (verified via confirmation email -- required for SES sandbox) |
| Receipt rule set | `mock-server-com-inbound` (active) |
| Receipt rule | `mock-server-com-forward` -- catch-all for `mock-server.com`, spam scan enabled |

### S3

| Resource | Details |
|----------|---------|
| Bucket | `mock-server-com-mail-<account-id>` |
| Encryption | AES256 (SSE-S3) |
| Public access | All 4 blocks enabled |
| Lifecycle | Objects expire after 30 days |
| Bucket policy | `ses.amazonaws.com` can `PutObject` (scoped to this account) |

### Lambda

| Resource | Details |
|----------|---------|
| Function | `mock-server-com-email-forwarder` |
| Runtime | `nodejs24.x` |
| Memory | 256 MB |
| Timeout | 30 seconds |
| Handler | `index.handler` |
| Log group | `/aws/lambda/mock-server-com-email-forwarder` (30-day retention) |
| Tests | `terraform/ses-email-forwarding/test/forwarder.test.js` (`node:test`, no dependencies), run on Node 24 by the `mockserver-infra` step `.buildkite/scripts/steps/ses-forwarder-test.sh` |

### IAM

| Resource | Details |
|----------|---------|
| Role | `mock-server-com-email-forwarder` |
| Permissions | `s3:GetObject` (mail bucket), `ses:SendRawEmail`, CloudWatch Logs create/put (scoped to specific log group in `var.region`) |

**SES sandbox + `ses:SendRawEmail` scope:** the account runs in the SES sandbox (no production access). In the sandbox, SES authorises `ses:SendRawEmail` against **both** the sender identity (the domain) **and** every recipient identity. The IAM policy therefore scopes the action to `identity/<domain>` **plus** one `identity/<address>` per `forward_to` recipient — scoping to the domain alone fails every forward with `AccessDenied` on the recipient identity.

### DNS Records

| Record | Type | Value | Purpose |
|--------|------|-------|---------|
| `mock-server.com` | MX | `10 inbound-smtp.us-east-1.amazonaws.com` | Route inbound email to SES |
| `_amazonses.mock-server.com` | TXT | SES verification token | Domain identity verification |
| `<token>._domainkey.mock-server.com` (x3) | CNAME | `<token>.dkim.amazonses.com` | DKIM signing |
| `_dmarc.mock-server.com` | TXT | `v=DMARC1; p=quarantine; rua=mailto:dmarc-reports@mock-server.com; ruf=mailto:dmarc-reports@mock-server.com; fo=1;` | DMARC policy |

**Not managed by this stack:** The apex TXT record. It is managed by `terraform/website/mcp-dns.tf`, which holds the SPF value `v=spf1 -all` beside the Google site verification and MCP registry values.

### SPF

`mock-server.com` publishes `v=spf1 -all`: no server is allowed to send mail with an envelope sender (MAIL FROM) at the apex. That is safe for the forwarder because SES never uses the apex as the envelope sender:

| Check | What the forwarder's mail carries | Result |
|-------|-----------------------------------|--------|
| SPF | MAIL FROM is SES's default, a subdomain of `amazonses.com`. No `aws_ses_domain_mail_from` exists for either domain, and the Lambda's `SendRawEmail` call sets no `Source` or `ReturnPath` (it strips any `Return-Path` header) | Checked against `amazonses.com`, so it passes; the apex `-all` is never consulted |
| DKIM | Easy DKIM signs with `d=mock-server.com` (or `d=learn-ice-hockey.com`) | Passes and aligns with the header From |
| DMARC | Header From is `noreply@<receiving domain>` | Passes through DKIM alignment; SPF does not align, which DMARC allows |

**If a custom MAIL FROM is ever added** (`aws_ses_domain_mail_from`), SPF must be published at that MAIL FROM subdomain (`v=spf1 include:amazonses.com -all`), as SES documents. SES requires that MAIL FROM to be a subdomain, so the apex `-all` stays.

**`learn-ice-hockey.com` has no SPF record.** This repository does not manage its apex TXT record (it holds a Google site verification value created outside Terraform), so its SPF must be added by hand, keeping the existing value in the same record set.

## Terraform Stack

| Property | Value |
|----------|-------|
| Directory | `terraform/ses-email-forwarding/` |
| AWS account | `mockserver-website` |
| Region | `us-east-1` |
| State backend | S3 (`mockserver-terraform-state`, key `ses-email-forwarding/terraform.tfstate`) |
| AWS CLI profile | `mockserver-website` (operations), `mockserver-build` (state backend) |

### Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `region` | `us-east-1` | AWS region |
| `domain` | `mock-server.com` | Domain for catch-all email |
| `forward_to` | `["jamesdbloom@gmail.com"]` | Destination addresses |
| `from_address` | `noreply@mock-server.com` | Rewritten From address |
| `email_retention_days` | `30` | S3 retention period |
| `alarm_email` | first `forward_to` address | Email for Lambda error alarm notifications |
| `enable_monitoring` | `true` | Create SNS topic, email subscription, and CloudWatch alarm (see below) |

## Configuration

### Changing or Adding Forwarding Addresses

1. Update `forward_to` in `terraform.tfvars`:
   ```hcl
   forward_to = ["jamesdbloom@gmail.com", "another@example.com"]
   ```
2. Run `./run.sh apply`
3. Click the SES verification link sent to any new address

### One-Time Manual Steps (After First Apply)

1. Click the SES email identity verification link sent to `jamesdbloom@gmail.com`
2. Confirm the SNS alarm subscription -- AWS sends a separate confirmation email to `alarm_email` (defaults to the first `forward_to` address). Click the "Confirm subscription" link in that email to start receiving alarm notifications.
3. Domain and DKIM verification happens automatically via DNS records
4. Send a test email to any `@mock-server.com` address to confirm forwarding works

## Failure Handling

- **Lambda error alarm**: A CloudWatch alarm monitors the forwarder Lambda `Errors` metric. When any error occurs (threshold >= 1 in a 5-minute period), an SNS notification is sent to the configured `alarm_email` address. This ensures failed forwards are noticed rather than silently lost. Like every alarm in this stack, it exists only when `enable_monitoring = true`.
- **From-disagreement alarm**: A CloudWatch log metric filter counts the log lines for messages dropped because SES and the Lambda read the From header differently. A second alarm notifies `alarm_email` when one occurs. These drops are not errors, so the error alarm does not see them. Also created only when `enable_monitoring = true`.
- **Large-message alarm**: A log metric filter counts messages left in S3 because they are larger than 10 MB as they would be sent, and a third alarm notifies `alarm_email`. The log line gives the message id, the size in bytes and the SES verdicts, so the message can be fetched from the bucket. Created only when `enable_monitoring = true`.
- **Not-forwarded count**: A log metric filter counts every message the forwarder drops, whatever the reason, as `EmailForwarder/<domain with dots replaced by dashes>-messages-not-forwarded` (for example `mock-server-com-messages-not-forwarded`). It has no alarm. Created only when `enable_monitoring = true`.
- **Raw email retention**: The raw MIME email is stored in the S3 bucket by SES *before* the Lambda is invoked. Even if the Lambda fails, the email remains in S3 for `email_retention_days` (default 30 days) and can be manually reprocessed. Mail is not lost on a transient Lambda failure.
- **No DLQ needed**: A dead-letter queue is not used because the raw email is already durably retained in S3. The alarm + S3 retention together cover the failure recovery path.
- **Multi-record retry semantics**: The Lambda iterates all `event.Records` (SES normally delivers one record per invocation). When all records fail, the function throws and Lambda retries the whole event (asynchronous invocation retries, up to two by default). When some records succeed and some fail, the function logs the error but does **not** throw — replaying a partially-succeeded batch would cause duplicate email delivery for the already-forwarded messages. A partial failure does not raise the `Errors` metric, so the error alarm does not fire for it; it shows only in the logs.
- **CloudWatch Logs IAM scope**: The Lambda execution role's `logs:CreateLogStream`/`logs:PutLogEvents` permission is scoped to the specific log group (`/aws/lambda/<domain>-email-forwarder` in `var.region`), not the account-wide `arn:aws:logs:*:*:*` wildcard.

## Disabling Monitoring (`enable_monitoring`)

The `enable_monitoring` variable (default: `true`) controls whether the SNS alarm topic, email subscription, CloudWatch error alarm, the From-disagreement and large-message metric filters and alarms, and the not-forwarded count are created. These resources all depend on the SNS management API.

Set `enable_monitoring = false` when `terraform apply` is run from a network where the SNS management API is unreachable -- for example, behind a corporate TLS-inspection proxy that stalls SNS API calls. The remaining resources (SES, S3, Lambda, IAM, Route 53) will deploy normally.

Once the core stack is deployed, the monitoring can be applied later from a network where SNS is reachable (such as AWS CloudShell or a direct internet connection):

```bash
# From a network with SNS access:
terraform apply -var="enable_monitoring=true"
```

## Operational Notes

- **Active receipt rule set**: `aws_ses_active_receipt_rule_set` **activates this rule set and deactivates any other active receipt rule set** in the same AWS account and region. Only one receipt rule set can be active at a time. Verify that no prior active rule set exists before applying, or accept that the existing one will be deactivated.
- **Forwarded email preserves original `To:`**: The forwarded email keeps the original `To:` header intact, so for the catch-all you can see which `@mock-server.com` address received the email. This is intentional.
- **Removing a forwarding address**: Removing an address from `var.forward_to` destroys that address's `aws_ses_email_identity` on the next `terraform apply`. This is the intended behaviour and is safe.
- **Spam, virus and DMARC verdicts**: SES checks each message (`scan_enabled = true`) and reports the results in the event it passes to the Lambda. It does not block or discard anything itself. The Lambda acts on the verdicts before it rewrites the message:

  The rules are checked in this order, and the first that matches decides. "Our domains" means `domain`, `additional_domains`, or a subdomain of one.

  | Condition | Action |
  |-----------|--------|
  | Virus scan `FAIL` (checked before the message is read) | Not forwarded |
  | The message is larger than 10 MB (10,000,000 bytes, the lower reading of SES's documented send limit) as it would be sent. The stored size is used; the rewrite changes it by only a few hundred bytes | Not forwarded. The large-message alarm fires when `enable_monitoring = true` |
  | No blank line between the headers and the body | Not forwarded |
  | A header section over 256 KB or 4,000 lines, a bare CR (one not followed by LF) or another line separator (VT, FF, FS, GS, RS, NEL, U+2028 or U+2029), a header line with no colon, or a header name that is not printable ASCII | Not forwarded. Trade-off: the message is read as UTF-8, so a raw 8-bit header in a legacy charset (not RFC 2047 encoded) can contain bytes that read as NEL, U+2028 or U+2029, for example some GBK or CP949 text, and such a message is dropped too. Encoded words and UTF-8 headers are not affected |
  | No From header | Not forwarded |
  | More than 8 From values, or From values longer than 16 KB in total, in the message or in SES's reading of it | Not forwarded |
  | A From header that cannot be parsed, or has no address, and whose text contains one of our domains; or SES's reading of From cannot be parsed and contains one of our domains but no address at them | Not forwarded |
  | More than one From mailbox, in one From header or across several, and one of them is at our domains | Not forwarded, whatever the DMARC result |
  | SES's own reading of the From header (`commonHeaders.from`) and the Lambda's disagree on whether it is at our domains | Not forwarded |
  | A From address at our domains and DMARC is not `PASS` | Not forwarded |
  | Spam `FAIL`, DMARC `FAIL` for another domain, a virus scan that is not `PASS` (`GRAY`, `PROCESSING_FAILED` or missing), a From header with no usable address (such as an empty group), a From header that cannot be parsed, or more than one From header | Forwarded with `[SUSPECT]` at the start of the subject |
  | Anything else | Forwarded unchanged |

  A message that is not forwarded is not an error: nothing is bounced, it is not retried, the error alarm does not fire, and the Lambda logs only the message id and the reason. The original stays in S3 for `email_retention_days`. Only the domain of each From address is compared, never the display name. Domains are compared in their ASCII (IDNA) form, so a full-width or other Unicode spelling of one of our domains counts as ours. So mail with a From at one of these domains must pass DMARC to be forwarded; mail sent as one of these domains through another provider that does not sign for it stays in S3. A forwarded message always has exactly one From header: the first is rewritten and any others are removed. Its display name is the first mailbox's name as the sender wrote it, and the original value, kept on one line and at most 16 KB, becomes the Reply-To. The `[SUSPECT]` tag is added in front of the existing subject, so encoded subjects stay readable, and is not added twice. If the Lambda's `VERIFIED_DOMAINS` setting is empty, the function fails when it starts, so every invocation errors (and the error alarm fires when `enable_monitoring = true`), rather than forwarding without the own-domain checks.

## Security

- **SES sandbox**: The account operates in SES sandbox mode. This is sufficient because the forwarder only sends to pre-verified destination addresses.
- **No public access**: The S3 bucket blocks all public access. Only SES (via bucket policy) and the Lambda function (via IAM) can access it.
- **Encryption**: All stored emails are encrypted at rest (AES256).
- **Spam and virus scanning**: The SES receipt rule has `scan_enabled = true`. SES only reports its spam, virus and DMARC results; the forwarder Lambda acts on them (see Operational Notes).
- **Retention**: Raw emails are automatically deleted after 30 days.
- **Least privilege IAM**: The Lambda role has only the minimum permissions needed (read from one bucket, send email, write logs).

## Cost

Estimated monthly cost for low-volume personal email (< 100 emails/month):

| Resource | Cost |
|----------|------|
| SES | Free (first 1,000 inbound + free tier outbound) |
| S3 | < $0.01 |
| Lambda | Free tier |
| Route 53 | $0 incremental (zone already exists) |
| CloudWatch | < $0.01 |
| **Total** | **< $0.10/month** |
