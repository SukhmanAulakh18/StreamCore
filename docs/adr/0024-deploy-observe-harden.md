# ADR-0024: Deploy, observe, harden: metrics and traces, a production Compose stack, one Terraform environment, and a security test pass

## Status
Accepted (2026-12-22). Implemented in Phase 9.

## Context
Phases 0 to 8 run on a laptop with `docker compose up`. Phase 9 makes StreamCore something a small team can run for real and watch. The roadmap lists:
- production images;
- OpenTelemetry, Prometheus and Grafana dashboards;
- backups, secrets and HTTPS;
- Terraform for one small environment, with budget alerts;
- runbooks;
- an SDK and a CLI, and API docs;
- a security test pass;
- published benchmark results.

Constraints that already exist:
- The control plane never writes to a customer cluster except through approved replay (ADR-0014, ADR-0019).
- Credentials never appear in logs, metrics, traces or AI reports (threat model T-3).
- Cluster credentials are encrypted with a keyring that has no default (ADR-0017).
- Tenants are isolated by row-level security (ADR-0018).
- The experimental engine is not production-ready and is not part of the deployment. Phase 9 deploys the control plane and console against real Kafka clusters.
- The project never fabricates numbers. A deployment that has not been applied is described as untested, not as running.

## Options considered
1. Kubernetes manifests or a Helm chart as the main deployment.
2. One VM running the production Compose stack, provisioned by Terraform, with a reverse proxy for HTTPS.
3. A managed container service per cloud (ECS, Cloud Run), with managed Postgres.

## Decision
Option 2. The target is a small team on one host. Kubernetes is more to run and learn than the product needs at this size, and a managed service ties the reference setup to one vendor. One VM with Compose is the same stack people already run locally, plus a proxy, secrets and backups. A Helm chart can come later if there is demand. It is not part of Phase 9.

### M9.1: Observability and image hardening
- **Metrics.** Micrometer with a Prometheus endpoint on a separate management port (`9091`). That port is not published by the production stack and is not covered by the app's session authentication, so it must never be exposed publicly. Domain metrics include:
  - replay jobs by state;
  - lab runs by result;
  - diagnostic reports by status;
  - Kafka admin call latency and errors by operation;
  - audit chain verification.
  Labels never carry topic names, group ids, emails or any free text from a cluster, so a metric cannot leak data or grow without bound.
- **Traces.** OpenTelemetry through Micrometer Tracing, exported over OTLP only when an endpoint is configured. Spans carry no payloads, record keys or credentials.
- **Logs.** Structured JSON logs (Spring Boot structured logging) carry the trace id. The existing credential redaction stays in force, and a test checks that no secret reaches a log line.
- **Stack.** A Compose profile `observability` runs an OpenTelemetry Collector, Prometheus and Grafana. All three images are pinned by digest, and the dashboards and alert rules are provisioned from files in the repository.
- **Images.** The images run as a non-root user, keep the healthcheck and are pinned by digest. In the production stack they get a read-only root filesystem, `no-new-privileges` and all capabilities dropped. CI produces an SBOM and scans the image. A scan finding is reported, and the gate is documented with its severity threshold.

### M9.2: Production stack, secrets, HTTPS, backups, runbooks
- **Stack.** `deploy/production/` holds a Compose file for one host: Caddy for HTTPS (automatic certificates, HSTS), the control plane, Postgres, and the optional observability profile. Kafka is the user's own cluster, not part of this stack.
- **Secrets.** Secrets come from files (Compose secrets and `*_FILE` variables), never from inline values or image layers. The production profile refuses to start with the development key, with the default database password or without a keyring.
- **Proxy.** Cookies are `Secure`. Forwarded headers are trusted only from the proxy.
- **Backups.** A scripted, encrypted `pg_dump` with retention. A restore drill test restores a dump into an empty database, then checks the row counts and the audit hash chain. The keyring is backed up separately from the dump: a backup without its keyring cannot decrypt cluster credentials, and that is intended.
- **Runbooks.** Install, upgrade, back up and restore, rotate the keyring, rotate the database password, a lost or compromised keyring, certificate problems, and how to read each alert. Each runbook names the alert or symptom that leads to it.

### M9.3: One Terraform environment with budget alerts
- One small environment on AWS (chosen 2026-12-22: budget alerts are built in, through AWS Budgets, and it is the most common choice). It contains:
  - one EC2 instance in a dedicated VPC, with an encrypted root volume and IMDSv2 required;
  - a security group that opens only 80 and 443. Operators reach the host through SSM Session Manager, not SSH;
  - an encrypted S3 bucket for backups, with public access blocked, versioning and lifecycle expiry;
  - an IAM role that lets the instance write only to that bucket;
  - an AWS Budgets alert, by email, with a monthly limit set by a variable.
- The AWS provider is pinned with a lock file.
- Terraform state is local by default, and the docs say how to move it to a remote backend.
- CI runs `terraform fmt -check` and `terraform validate`, plus a static policy check. Nothing is applied from CI.
- The docs separate what was validated from what was applied. Until someone applies the environment, it is described as validated, not as tested in a real account. The estimated monthly cost is given only from the provider's published prices, with the date it was read.

### M9.4: API docs, CLI and SDK
- The OpenAPI file, already checked against the code by `ApiContractTest`, is published as static HTML in the docs, with no third-party scripts at view time.
- **Access tokens.** A CLI needs non-browser credentials, so this milestone adds personal access tokens:
  - scoped to one workspace and limited to the user's role;
  - stored hashed, with expiry and revocation;
  - audited when created, used and revoked;
  - never shown again after creation.
- A Java CLI (`streamcore`, built with picocli) covers clusters, topics, consumer lag, diagnostics and replay plans. It never handles a production replay confirmation non-interactively.
- The Java SDK is the CLI's own client library, published as a module. Other languages are left to OpenAPI generators and are not maintained here.

Implementation notes (M9.4):
- Tokens are refused more than account and token endpoints: also API-key creation, invites, member changes, and changes that decide whether a replay target is a sandbox, because each would be a way around the rule that a person confirms a production replay. Workspace API keys (ADR-0016) behave as before, including that an admin key can approve a production replay.
- The API reference is rendered by a small script in this repository. Redocly CLI lints and bundles the contract; its `build-docs` page loads its renderer from a CDN.
- The CLI and client accept plain `http` only for loopback addresses, so a token is not sent in clear over a network.

### M9.5: Security test pass and benchmark publication
- **Dynamic scan.** OWASP ZAP runs a baseline and an API scan against the production stack in CI, on a throwaway database. Each finding is fixed or recorded with a reason.
- **Manual review.** A pass over the threat model (T-1 to T-18), with a test reference for each control. The pass checks authentication, CSRF, the session, row-level security bypass attempts, the replay confirmation, and secrets in logs, metrics and traces.
- **Benchmarks.** One page collects the benchmark results already measured in Phase 6 and Phase 7, each with its environment and date. New numbers are added only from new runs.

## Consequences
- An operator gets one documented way to run StreamCore with HTTPS, backups and monitoring, on one host. High availability of the control plane is not covered: one host means downtime during upgrades and host failures, and the runbooks say so.
- Metrics and traces add a surface that could leak data. Fixed label sets and a test for secrets in logs, metrics and traces keep that in check.
- Personal access tokens add a new credential type, and with it threat-model entries and tests.
- The Terraform environment depends on one cloud's API. Moving to another cloud means rewriting it, though the Compose stack on the VM stays the same.
- Some steps cannot be verified without an account: applying Terraform, a budget alert firing, a real certificate being issued. The docs mark them as not verified until someone runs them.
