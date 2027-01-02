# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/). Versions follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html); while the version is `0.x` the API may still change. One version covers the whole repository (ADR-0025, [release checklist](docs/release.md)).

## [Unreleased]

### Changed

- The Codespaces setup runs the 0.3.0 release images and turns on passkeys for the codespace's address.

## [0.3.0] - 2027-01-01

### Added

- GitHub Codespaces setup (`.devcontainer/`): starts the 0.2.0 release images with Kafka and the demo producer, a key and setup token made for that codespace, and Secure cookies ([docs/deploy/codespaces.md](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/deploy/codespaces.md)).
- A model regression gate: the `Model evaluation` workflow also runs weekly and when the model path, rules, runbooks or cases change, and fails on a score drop beyond the baseline's measured tolerance, a failed injection case or a case without an answer. It skips until a measured baseline (`model-baseline.json`) is committed ([evaluation](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/diagnostics/evaluation.md#model-regression-gate-m114)).
- Consumer group offset resets by request and approval ([ADR-0038](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/adr/0038-consumer-group-offset-reset.md)): a per-partition plan of what would be skipped or read again, the replay roles and second approver, applied only to an empty group, audited, with an optional model proposal. Tested against Testcontainers Kafka only.
- Passkeys (WebAuthn) as an additional second factor after the password, off until `STREAMCORE_AUTH_PASSKEYS_RP_ID` and `STREAMCORE_AUTH_PASSKEYS_ORIGINS` are set; they need TOTP, and turning TOTP off removes them ([ADR-0037](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/adr/0037-passkeys-as-a-second-factor.md), [second factor](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/auth/mfa.md#passkeys)). Tested with a software authenticator, not with a real device.

### Fixed

- A dead letter queue that grows more slowly than the 15-second sample window (one message every 20 seconds, as in the demo) was reported as "holds messages" and not growing. The diagnosis now also counts the queue's records of the last 5 minutes from the broker's time index (no record is read) and reports it as receiving messages.
- The console page has a meta description.

## [0.2.0] - 2026-12-29

### Public demo on AWS

- `cloudshell-deploy.sh` puts a demo online from AWS CloudShell: Terraform, the stack over SSM, the URL and the one-time setup token ([runbook](docs/runbooks/public-demo.md), ADR-0036). Not yet run against AWS.
- `deploy/production/demo.compose.yaml` adds a private single-node Kafka and the demo producer to the production stack; CI starts it.
- Terraform: `domain_name` is optional (`<Elastic IP>.sslip.io`), new `demo` variable and `url` output; the Elastic IP is attached by an association.
- Releases also publish the demo producer image (amd64 and arm64) with provenance and SBOM attestations.

### Walkthrough fixes: console and audit log

- Console: on narrow screens, lists with actions (clusters, members, invites, API keys, access tokens, webhooks, SCIM groups, audit) show one card per row, so no action is off the side.
- Console: the workspace navigation and cluster tabs wrap instead of being clipped on a phone.
- Console: second-factor setup wraps the secret and address on a phone and shows one warning instead of two.
- Console: the workspace danger zone lines up with the other settings blocks.
- Console: guardrail changes show at once, say "Saving…" and "Saved", and go back with an error if refused.
- Console: deleting a workspace or cluster, leaving, removing a member and revoking a key, token or invite are confirmed on the page.
- Console: the suggested workspace address keeps the base letter of accented letters.
- Audit: the action filter matches prefixes (`replay` finds every `replay.*` action).
- Audit: rows name their target (`targetLabel` in the API) and keep the raw details behind "Details".
- Audit: the joining user, not `system`, is the actor of new `invite.accepted` and `member.joined` events.
- Console: the clusters page says what StreamCore can write instead of "Access is read-only".
- Console: a Lab run says whether its result was expected, given the seeded bugs.
- Console: the invite page no longer requests `/api/v1/me` for a signed-out visitor (`signedIn` in the invite preview).

### Changed

- Redaction also matches names that contain `email`, `phone`, `mobile`, `address`, `password`, `secret` or `token` (and `ssn`, `card`, `iban` as words), and masks email addresses, phone and card numbers inside any text ([ADR-0034](docs/adr/0034-value-pattern-masking.md)).
- Deleting a cluster cancels its planned and approved replays and is refused while one is running; its replays keep showing its name.
- Event payloads now redact `email`, `emailAddress`, `phone`, `phoneNumber` and `address` by default ([redaction](docs/control-plane/README.md#redaction-threats-t-9-and-t-35)). An installation that sets `streamcore.events.redact-fields` keeps its own list.
- Renaming a workspace is for owners in a signed-in session; admins, API keys and access tokens get 403.
- The build uses Gradle 9.9.4 (wrapper and build images).
- Console: guardrails, webhooks and SCIM moved from Members to a new Settings page, which also renames the workspace.
- Console: pages fit a 390 px screen; an unreachable cluster, a second-factor or SSO refusal, closed registration, an empty webhook allowlist, a stopped Toxiproxy and unconfigured SSO are each explained; a DLQ opens on its failed events.

### Fixed

- Email addresses and phone numbers in dead letter failure reasons and headers are masked wherever events are shown.
- A consumer slowly falling behind a quiet topic is reported as `consumer-lag-growing` ([diagnostics](docs/diagnostics/README.md)).
- `streamcore replay cancel` prints the state after the cancel, not the one before.
- Documented `docker compose` commands name the `app` service, not `control-plane`.
- The API description and README name topic creation among the writes to Kafka.
- A slow consumer that had not reached every partition within the sample window is no longer reported as stalled ([diagnostics](docs/diagnostics/README.md)).
- A refused webhook host names the `url` field, so the console shows the error instead of nothing.
- Reloading or opening a link to a topic or group whose name has a dot (such as `orders.dlq`) shows the page, not a 404.

### Added

- The running app serves its API description at `/openapi.yaml`, linked at the foot of the console.
- The demo stack writes invented failed orders to `orders.dlq`, so failure reasons and their masking can be seen.
- Create a topic from the console, the API or `streamcore topics create`; a production cluster needs an admin and the typed name ([ADR-0032](docs/adr/0032-topic-creation.md)).
- The replay form suggests the target cluster's topics and can create a new one.
- Change your display name or email on the Account page; a new email needs the password and signs out other sessions.
- An owner can delete a workspace from Settings; its audit log is kept ([ADR-0033](docs/adr/0033-workspace-deletion.md)).
- The CLI lists, reads and cancels replays and approves sandbox replays; a production replay is still approved in the console ([CLI](docs/cli/README.md#approving-replays)). Its config file now follows `$XDG_CONFIG_HOME` and `$HOME`, and the documented examples use names the demo stack has.
- Second-factor setup shows a QR code.
- The installation's operator can turn off a lost second factor and create a one-time password reset link, with a command on the host ([how](docs/auth/mfa.md#operator-reset)).
- Diagnostic reports are deleted after 30 days or beyond 100 per cluster; a report a replay was planned from is kept.
- Passwords built from something guessable, such as `password1234`, are now rejected as common.
- Diagnosis reports put the likely main cause first and say which finding likely caused another ([how](docs/diagnostics/README.md#cause-ranking)).
- The diagnosis model can propose a replay, which a person plans and approves like any other; off unless a workspace enables it ([guide](docs/diagnostics/README.md#proposed-replays)).
- [Kafka incident runbooks](docs/runbooks/kafka-incidents.md): each diagnostic finding links its section, the optional model can read them and cite one (checked to exist), and the evaluation scores runbook precision and recall.
- A TOTP second factor with recovery codes for password sign-in, and a per-workspace "require a second factor" with an audited owner fallback ([guide](docs/auth/mfa.md)).
- Single sign-on with OpenID Connect: provider sign-in, linked identities, and a per-workspace "require single sign-on" with an audited owner fallback ([setup](docs/auth/sso.md)). In the production stack it is off unless the `STREAMCORE_OIDC_*` variables are set; upgrading needs no new secret file.
- SCIM 2.0 provisioning per workspace: an identity provider adds and removes members and maps groups to roles, and deprovisioning revokes sessions, tokens and API keys in one transaction ([setup](docs/auth/scim.md)). The first verified single sign-on claims an account SCIM created.
- A read-only MCP endpoint (`POST /mcp`) for AI assistants, behind personal access tokens, with audit, metrics and a per-token rate limit ([guide](docs/mcp/README.md)).
- Signed webhooks per workspace for diagnostic findings, finished lab runs and replays awaiting approval, in JSON, Slack or PagerDuty format, with retries and a delivery log ([setup](docs/webhooks.md)).
- Diagnostics evaluation set v2: 45 cases, 6 of them captured from real lab runs, 11 prompt-injection cases with their own metric, and a fixed held-out split.
- The diagnosis model's prompt and tools are cached, and each report records its tokens, latency and estimated cost. Model requests emit OpenTelemetry GenAI spans and metrics, with alerts on failure rate and spend, and an optional daily token budget per workspace.

## [0.1.0] - 2026-12-27

The first release, covering Phases 0 to 9 of the [roadmap](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/plan/roadmap.md). The storage engine is experimental: it is not production-ready and not Kafka-compatible.

Before trying it, read the [known limitations](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/known-limitations.md).

### Added

- Experimental single-node durable log: versioned binary record format, CRC32C, segment rotation, sparse index, restart recovery and retention.
- Experimental broker: topics and partitions, a bounded producer queue with group commit, a network protocol (v1), consumer offsets, graceful shutdown and a kill -9 crash test.
- Experimental replication: a Ratis controller, pull-based replication with leader epochs, a high watermark, truncation of divergent logs and a seeded fault test.
- Web console and Spring Boot control plane for Kafka clusters: register and test a cluster, topics and partitions, an event explorer with redaction, consumer groups with lag and a live lag view. A Docker Compose stack with a demo producer.
- Accounts, workspaces, roles and API keys.
- Reliability lab with nine experiments, a DLQ view, and replay with a dry run, a sandbox default, approval and audit.
- Diagnostics: rule-based reports with cited evidence, and an optional model, off by default, whose answer is labelled unverified.
- Benchmarks: JMH suites and an open-loop load generator, with published results and their environment.
- One-host production stack behind Caddy (HTTPS), encrypted backups with a restore drill, metrics, traces, logs, dashboards, alerts and runbooks.
- Terraform for one small AWS environment (checked statically, not applied).
- Personal access tokens, a Java CLI and client library, and static API docs.
- Optional second approver for production replays, per workspace and off by default.
- Optional payload visibility by role: an owner can hide record keys, values and header values below a chosen role.
- An upgrade test in CI that starts the previous release, seeds data and upgrades it to the new version.

### Security

- Credential encryption, audit log, SSRF guard, tenant isolation tests.
- API keys cannot manage members, invites or API keys; those need a signed-in session.
- A password change ends the user's other sessions and revokes their personal access tokens. Login rate-limit counters are kept in PostgreSQL, so all instances share them.
- A guard in the production profile that refuses unsafe defaults, file-based secrets and hardened images with an SBOM and a scan in CI.
- A nightly audit-chain check against anchors in an S3 bucket with Object Lock, with alerts for a broken chain and a stale check.
- Every Gradle dependency is pinned by its SHA-256 checksum, and CodeQL scans the Java and TypeScript code.
- An OWASP ZAP baseline and API scan in CI, and a [threat-model review](https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/security/review-2026-12.md) that lists five gaps.

[Unreleased]: https://github.com/SukhmanAulakh18/StreamCore/compare/v0.3.0...HEAD
[0.3.0]: https://github.com/SukhmanAulakh18/StreamCore/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/SukhmanAulakh18/StreamCore/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/SukhmanAulakh18/StreamCore/releases/tag/v0.1.0
