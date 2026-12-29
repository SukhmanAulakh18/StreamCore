# StreamCore on AWS (Terraform)

One small environment for the single-host deployment of [ADR-0024](../../../docs/adr/0024-deploy-observe-harden.md), milestone M9.3.

**Status: validated statically. Not applied in a real AWS account.** See [What was checked](#what-was-checked).

## What it creates

- A VPC with one public subnet, an internet gateway and a route table. The default security group is emptied.
- A security group: inbound TCP 80 and 443 from `allowed_ingress_cidrs` (default: anywhere), all outbound.
- One Graviton EC2 instance (default `t4g.small`) on the latest Amazon Linux 2023 arm64 AMI, with an encrypted gp3 root volume, IMDSv2 required (hop limit 1) and no SSH key pair. First boot installs Docker, Compose, git and `age` (pinned release, checksum verified; see [The age binary](#the-age-binary)).
- An Elastic IP.
- A private, versioned, encrypted S3 bucket `<name>-backups-<account>-<region>` that refuses non-TLS requests and expires objects.
- An IAM role for the instance: Session Manager access, list the backup bucket, read and write objects under `streamcore-backups/`. No delete.
- A second S3 bucket with Object Lock for [audit anchors](#audit-anchor-bucket).
- A monthly AWS Budgets cost budget with email alerts.

Design notes:

- **Public IP, no NAT gateway.** There is one host and it serves HTTPS itself. A NAT gateway is billed by the hour and would not remove the public entry point. The security group is the inbound control.
- **Open egress.** The host needs SSM, S3, package and image registries, a certificate authority and your Kafka brokers, whose addresses are not known here. Restrict it if yours are fixed.
- **Kafka is not created.** The control plane connects to your own cluster. Make sure it is reachable from the Elastic IP, or add your own private connectivity.
- **No high availability.** One host and one root volume, which holds the database. Backups are the recovery path.
- **The AMI does not move on its own.** Changes to the latest AMI are ignored, so that `apply` never replaces the host and its volume by surprise. Patch with `dnf` on the host, or replace it deliberately with `-replace=aws_instance.host` after a tested backup.

## Prerequisites

- Terraform 1.9 or newer (checked with 1.17.3). S3 state locking with `use_lockfile` needs 1.11 or newer.
- An AWS account and credentials allowed to manage VPC, EC2, IAM, S3 and Budgets resources.
- A domain name you control, or none: without `domain_name` the name is `<Elastic IP with hyphens>.sslip.io` ([public demo](../../../docs/runbooks/public-demo.md), which runs all of this from CloudShell).
- For shell access: the AWS CLI and its Session Manager plugin.

## Apply

```sh
cd deploy/terraform/aws
cp terraform.tfvars.example terraform.tfvars   # edit it; it is ignored by git
terraform init
terraform plan -out=tfplan
terraform apply tfplan
```

| Variable | Default | Meaning |
|---|---|---|
| `region` | none | AWS region |
| `domain_name` | `null` | Name Caddy will serve; `null` uses `<Elastic IP with hyphens>.sslip.io` |
| `budget_monthly_usd` | none | Monthly budget in USD |
| `budget_alert_emails` | none | 1 to 10 alert recipients |
| `name` | `streamcore` | Resource name prefix |
| `instance_type` | `t4g.small` | Graviton types only |
| `demo` | `false` | Adds a 2 GiB swap file on first boot, for the [public demo](../../../docs/runbooks/public-demo.md#sizing) |
| `root_volume_gb` | `20` | Root volume size |
| `backup_retention_days` | `30` | Days before a backup object expires |
| `backup_noncurrent_days` | `30` | Days an expired or overwritten version is kept |
| `backup_kms_key_arn` | `null` | Use a KMS key instead of SSE-S3; the role then gets `kms:GenerateDataKey` and `kms:Decrypt` on it |
| `anchor_retention_days` | `400` | Object Lock retention of audit anchors; cannot be shortened for anchors already written |
| `allowed_ingress_cidrs` | `["0.0.0.0/0"]` | Who may reach 80 and 443 |
| `tags` | `{}` | Extra tags |

If you set `domain_name`, create a DNS `A` record for it pointing at the `public_ip` output. The `url` output is the console's address. If you narrow `allowed_ingress_cidrs`, Caddy's HTTP and TLS certificate challenges will fail unless the certificate authority can still reach the host; you then need another way to get a certificate.

Whether 2 GiB of memory (`t4g.small`) is enough for the production stack, with or without the observability profile, has not been measured.

## Connect

```sh
terraform output -raw ssm_session_command   # prints: aws ssm start-session --region ... --target i-...
```

First boot takes a few minutes. Check it with `sudo cloud-init status --wait` and `sudo tail -n 50 /var/log/cloud-init-output.log`, then `docker compose version` and `age --version`.

## Install the stack

The stack is [`deploy/production/`](../../production/). Follow the [install runbook](../../../docs/runbooks/install.md), which starts after `apply`: get the source into `/opt/streamcore/app`, generate the secrets, add the backup public key, `docker compose up`.

What the instance already provides:

| Path or variable | Meaning |
|---|---|
| `/opt/streamcore/app` (`STREAMCORE_COMPOSE_DIR`) | Where the repository goes; the Compose project is `deploy/production/` in it |
| `/opt/streamcore/backups` | Local backup copies (root only) |
| `/opt/streamcore/secrets` (`STREAMCORE_SECRETS_DIR`) | Root-only directory for secret files |
| `/opt/streamcore/deploy.env` | Non-secret values: `DOMAIN_NAME`, `AWS_REGION`, `BACKUP_BUCKET`, `BACKUP_PREFIX`, `ANCHOR_BUCKET`, `ANCHOR_PREFIX` and the two directories |

`deploy.env` is written on first boot only. If you later change `domain_name`, edit the file on the host.

Terraform and first boot write no secret, so none is in user data or state. `deploy/production/init-secrets.sh` generates them on the host; see [secrets](../../../docs/deploy/production.md#secrets). Keep a copy of the keyring elsewhere, apart from the database backups.

If Session Manager logging is enabled in your account, what you type or print in a session may be recorded.

**Backups are uploaded from the host, not from a bridge-network container:** the hop limit of 1 keeps such containers from getting the instance's AWS credentials. [`backup.sh`](../../production/backup.sh) does this ([runbook](../../../docs/runbooks/backup-and-restore.md)).

## Audit anchor bucket

A second bucket holds the [audit-chain anchors](../../../docs/runbooks/audit-chain.md): Object Lock in **COMPLIANCE** mode with a default retention of `anchor_retention_days`, versioning, no public access, TLS only, the same encryption as the backup bucket, and expiry after the retention. The instance role can add, read and list objects there; it has no delete, retention or bucket-configuration permission.

Compliance mode means that **nobody, not even the account root, can delete an anchor or shorten its retention** until it ends. `terraform destroy` therefore cannot remove the bucket while it holds a locked anchor, and AWS charges for the storage until then (closing the account is the only other way out). Choose the retention before the first apply; try it with a few days first if unsure.

On a stack that already exists, `terraform apply` creates the bucket and updates the user data (which stops and starts the instance), but the user data does not run again: add `ANCHOR_BUCKET` to `/opt/streamcore/deploy.env` yourself.

## The age binary

`user_data.sh.tftpl` pins age v1.4.0 (linux/arm64) by sha256. age publishes no checksum file; each release binary has a [Sigsum proof](https://github.com/FiloSottile/age/blob/v1.4.0/SIGSUM.md) instead. The pinned file was checked against its proof with `sigsum-verify` v0.13.1, the two keys in that page and policy `sigsum-generic-2025-1` (a copy with one byte appended was rejected). First boot only compares the sha256; it does not run `sigsum-verify`. Repeat the check before changing the version or the hash:

```bash
base=https://github.com/FiloSottile/age/releases/download/v1.4.0
curl -fsSLO $base/age-v1.4.0-linux-arm64.tar.gz -O $base/age-v1.4.0-linux-arm64.tar.gz.proof
go install sigsum.org/sigsum-go/cmd/sigsum-verify@v0.13.1
# age-sigsum-key.pub: the two ssh-ed25519 lines from SIGSUM.md
"$(go env GOPATH)/bin/sigsum-verify" -k age-sigsum-key.pub -P sigsum-generic-2025-1 \
  age-v1.4.0-linux-arm64.tar.gz.proof < age-v1.4.0-linux-arm64.tar.gz && sha256sum age-v1.4.0-linux-arm64.tar.gz
```

## State

State is local (`terraform.tfstate`, ignored by git). It holds resource details such as the alert email addresses: protect it and keep a copy, because Terraform cannot manage the resources without it.

To move it to S3 with locking, create a separate private, versioned bucket, uncomment the `backend "s3"` block in [versions.tf](versions.tf), set the bucket name and run `terraform init -migrate-state`. `use_lockfile = true` locks with an object in the same bucket, so no DynamoDB table is needed.

## Budget alerts

AWS Budgets emails `budget_alert_emails` when actual cost passes 80% of `budget_monthly_usd`, and when the forecast for the month passes 100%.

- The budget covers **the whole account**, not only these resources.
- It **only alerts**. Nothing is stopped or deleted.
- Billing data is not real time, so an alert can lag the spend by hours or more, and a forecast needs some usage history before it exists. Neither behaviour has been observed for this setup.

## Cost

Estimate for `us-east-1`, default sizes, on-demand, 730 hours a month, before tax, credits or free tier. Unit prices were read on 2026-12-22 from the AWS Price List bulk files (`https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/<service>/current/us-east-1/index.csv` for `AmazonEC2`, `AmazonVPC`, `AmazonS3` and `AWSDataTransfer`). Prices change and differ by region.

| Item | Unit price | Monthly |
|---|---|---|
| `t4g.small` Linux instance | $0.0168 per hour | $12.26 |
| Root volume, 20 GB gp3 | $0.08 per GB-month | $1.60 |
| Public IPv4 address (Elastic IP, in use or idle) | $0.005 per hour | $3.65 |
| **Fixed total** | | **$17.51** |

Not in the total, because they depend on use:

| Item | Unit price |
|---|---|
| S3 Standard storage, first 50 TB (includes old versions) | $0.023 per GB-month |
| S3 PUT, COPY, POST, LIST | $0.005 per 1,000 |
| S3 GET and other requests | $0.004 per 10,000 |
| Data transfer out to the internet, first 10 TB, beyond the free tier | $0.09 per GB |
| T4g surplus CPU credits (T4g runs in unlimited mode by default) | $0.04 per vCPU-hour |

A `t4g.medium` ($0.0336 per hour, read 2026-12-29) makes the fixed total $29.78.

Data transfer to your Kafka cluster, KMS (if used) and any Session Manager logging are not estimated.

## Destroy

`terraform destroy` removes everything, **including the root volume and the database on it**. Take a backup first. The bucket is deliberately not force-destroyed, so destroy fails while it holds any object version. Either empty it first (the S3 console's "Empty" action removes all versions), or keep the bucket by removing `aws_s3_bucket.backups` and the `aws_s3_bucket_*.backups` resources from state with `terraform state rm` before destroying. The [anchor bucket](#audit-anchor-bucket) cannot be emptied while its anchors are locked: remove `aws_s3_bucket.anchors` and the `aws_s3_bucket_*.anchors` resources from state the same way.

## What was checked

```sh
scripts/terraform-check.sh   # from the repository root
```

It runs `terraform fmt -check`, `terraform init -backend=false`, `terraform validate` and, if installed, `checkov` (3.4.15 used; set `REQUIRE_CHECKOV=1` to fail without it). On 2026-12-22, again after the M9.2 change to the first-boot script, with Terraform 1.17.3 and provider `hashicorp/aws` 6.75.0: format and validate passed; checkov reported 85 passed, 0 failed, 8 skipped. On 2026-12-27, with the anchor bucket: format and validate passed and checkov reported 110 passed, 0 failed, 12 skipped. The lock file covers `linux_amd64`, `linux_arm64` and `darwin_arm64`.

Skipped checks, each marked in the code:

| Check | Reason |
|---|---|
| `CKV2_AWS_11` VPC flow logs | Log storage cost and no consumer for them on a one-host environment |
| `CKV_AWS_260` port 80 open | ACME HTTP challenge and the redirect to HTTPS |
| `CKV_AWS_88` instance has a public IP | The host serves HTTPS itself; no load balancer or NAT |
| `CKV_AWS_126` detailed monitoring | Billed extra and nothing alarms on it |
| `CKV_AWS_18` S3 access logging | Needs a second bucket; use CloudTrail data events if access must be audited |
| `CKV_AWS_144` cross-region replication | Doubles storage for a one-host environment |
| `CKV_AWS_145` KMS encryption | SSE-S3 by default; `backup_kms_key_arn` selects KMS |
| `CKV2_AWS_62` S3 event notifications | Nothing consumes them |

**Not verified**, because nothing has been applied: that `plan` and `apply` succeed against AWS, the first-boot script on a real instance, Session Manager access, the IAM permissions in practice, budget emails, and certificate issuance.
