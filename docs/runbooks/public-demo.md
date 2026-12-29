# Public demo on AWS

Leads here: you want a public StreamCore with data in it, at `https://<Elastic IP with hyphens>.sslip.io`, and you have an AWS account. Everything runs from [AWS CloudShell](https://console.aws.amazon.com/cloudshell/) in your browser, so no AWS key is created or copied anywhere. The design is [ADR-0036](../adr/0036-public-demo-on-aws.md).

**It has not been run against AWS.** See [Not verified](#not-verified).

The demo is for showing the product. Do not register a Kafka cluster with real data on it: it has no backups and one host.

## What it costs

`us-east-1`, on demand, 730 hours a month, before tax, credits or free tier. Instance prices were read on 2026-12-29 from the AWS Price List bulk file for `AmazonEC2` (effective 2026-12-01); the other two on 2026-12-22 ([Terraform README](../../deploy/terraform/aws/README.md#cost)).

| Item | Unit price | Monthly |
|---|---|---|
| `t4g.small` instance | $0.0168 per hour | $12.26 |
| 20 GB gp3 root volume | $0.08 per GB-month | $1.60 |
| Public IPv4 address | $0.005 per hour | $3.65 |
| **Total** | | **$17.51** |

With `--build` the instance is `t4g.medium` ($0.0336 per hour), for $29.78 in total. Data transfer out beyond the free tier is $0.09 per GB, and a `t4g` instance that stays above its CPU baseline is billed $0.04 per vCPU-hour; neither was estimated. The budget the script creates (default $30) emails you; it stops nothing.

## What it creates

In one region: a VPC with one public subnet, a security group open on ports 80 and 443 only, one EC2 host (no SSH; Session Manager) with an Elastic IP, two private S3 buckets (backups and audit anchors, unused by the demo until you set up [backups](backup-and-restore.md)), an IAM role for the host and an account-wide budget alert.

On the host: the [production stack](../deploy/production.md) plus [`demo.compose.yaml`](../../deploy/production/demo.compose.yaml), which adds a single-node Kafka and the [demo producer](../../demo-producer/README.md) and registers the broker as the sandbox cluster `demo-kafka`. Kafka publishes no port and sits on an internal network that only the application and the producer join.

## Deploy

Open CloudShell **in the region you deploy to** (top right of the AWS console; the default is N. Virginia, `us-east-1`), and paste, with your tag and address:

```sh
TAG=v0.2.0
git clone --depth 1 --branch "$TAG" https://github.com/SukhmanAulakh18/StreamCore.git "/tmp/streamcore-$TAG"
bash "/tmp/streamcore-$TAG/deploy/terraform/aws/cloudshell-deploy.sh" --release "$TAG" --email you@example.com
```

Terraform shows its plan and asks; answer `yes`. The run ends by printing the URL and the one-time setup token.

`TAG` must be a release that contains this script, with both images published and public ([releasing](../release.md)). The clone, rather than `bash <(curl ...)`, means that a cut-off download cannot run as a partial script, that you can read what you run, and that Terraform and the host use the same tag. Never deploy a branch.

### If there is no release

Build the two images on the host from an exact commit (a `t4g.medium`, and several more minutes):

```sh
COMMIT=<full 40-character commit ID>
git clone https://github.com/SukhmanAulakh18/StreamCore.git /tmp/streamcore
git -C /tmp/streamcore checkout "$COMMIT"
bash /tmp/streamcore/deploy/terraform/aws/cloudshell-deploy.sh --build --ref "$COMMIT" --email you@example.com
```

## Sign in first

Open the printed URL at `/register`, fill in the form and paste the token into **Setup token**. Do it right away. Nobody can create an account without that token, and after the first account exists it creates no other: others join by invitation. The token appears only in your CloudShell; it travels from the host encrypted to a key made for that run, so it is not in the SSM command history. While no account exists, running the script again prints it again.

The first account owns the workspace with `demo-kafka`: topics, consumer lag (`fulfillment` falls behind on purpose), the dead-letter topic and diagnosis have data a few seconds after start.

## Run it again, update it

The same command is safe to repeat: Terraform changes only what differs, secrets and data are kept, and a newer `TAG` updates the stack. Take a [backup](backup-and-restore.md) first if the data matters to you; no upgrade between two releases has been run.

## Keep the Terraform state

The state is `~/.streamcore-demo/<region>/terraform.tfstate` in CloudShell. CloudShell keeps a separate home directory per region and [deletes it 120 days after your last session in that region](https://docs.aws.amazon.com/general/latest/gr/cloudshell.html). Download a copy (CloudShell: **Actions**, **Download file**) and upload it back to the same path if it is gone. The script refuses to create a second host when the state is empty and a `streamcore` instance exists. To keep the state in S3 instead, see [State](../../deploy/terraform/aws/README.md#state).

## Tear down

```sh
bash "/tmp/streamcore-$TAG/deploy/terraform/aws/cloudshell-deploy.sh" --destroy
```

(Clone again first if `/tmp` was cleared; add `--region` if you deployed elsewhere.) This deletes the host and the database on it. It fails at a bucket that holds backups or locked audit anchors: see [Destroy](../../deploy/terraform/aws/README.md#destroy). Without the state file, delete the resources tagged `Project=streamcore` in the console.

## When something fails

- **Cannot pull the image:** the tag is not released or the ghcr.io package is still private.
- **The HTTPS wait times out:** `aws ssm start-session --target <instance>`, then `cd /opt/streamcore/app/deploy/production && sudo docker compose logs caddy`. `sslip.io` is shared by many people, so a certificate authority's rate limit for it can refuse a new certificate for a while.
- **The install fails on the host:** the full log is `/var/log/streamcore-install.log`.

## Sizing

Measured locally on 2026-12-29 (linux/amd64, Docker 29.9.3, images built from commit `2fc44e0`), with `docker stats` while a script read topics, a topic's events, consumer groups, dead letters and diagnoses for seven to ten minutes:

| Container | Highest sample | Limit |
|---|---|---|
| Kafka | 392 MiB | 768 MiB |
| Control plane | 317 MiB | 768 MiB |
| Demo producer | 81 MiB | 256 MiB |
| Postgres | 60 MiB | 384 MiB |
| Caddy | 17 MiB | 128 MiB |

The highest samples add up to under 0.9 GiB. In a second run with all five containers inside one 1.5 GiB memory cgroup without swap, the peak (page cache included) was 993 MiB and no process was killed. That is why the demo uses `t4g.small` (2 GiB), with a 2 GiB swap file as a margin; the sum of the limits is more than the host has. It is a light load by one user, not a load test.

## Not verified

Nothing was run on AWS: not the script in CloudShell, `apply`, the first boot, Session Manager or Run Command, the image pull from ghcr.io, the build on the host, `sslip.io` resolution, certificate issuance, budget emails or `destroy`. The script's steps were run locally with stand-ins for `aws`, `terraform`, `curl` and `docker`. Memory and CPU were not measured on arm64 or on a `t4g` instance.
