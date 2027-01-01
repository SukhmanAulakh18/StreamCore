# Architecture decision records

One file per decision, never edited after it is accepted (supersede it with a new ADR instead). Template: Status · Context · Options · Decision · Reasons · Trade-offs · Validation · Revisit when.

| ADR | Decision | Status |
|---|---|---|
| [0001](0001-append-only-segmented-log.md) | Append-only segmented log for the engine | Accepted |
| [0002](0002-separate-experimental-engine-from-kafka.md) | Keep the experimental engine separate from user workloads | Accepted |
| [0003](0003-gradle-kotlin-dsl.md) | Gradle (Kotlin DSL) as the only Java build | Accepted |
| [0004](0004-java-21.md) | Java 21 for the engine and backend | Accepted |
| [0005](0005-postgresql-metadata-only.md) | PostgreSQL for metadata only | Accepted |
| [0006](0006-explicit-flush-policies.md) | Explicit flush policies; publish records only after the write | Accepted |
| [0007](0007-self-hosted-first.md) | Self-hosted first; hosted edition uses synthetic workloads | Accepted |
| [0008](0008-recovery-truncate-tail-fail-elsewhere.md) | Recovery: truncate the active tail, fail loudly elsewhere | Accepted |
| [0009](0009-apache-2-license.md) | Apache License 2.0 | Accepted |
| [0010](0010-partitioning-by-crc32c.md) | Partition keyed records by CRC32C; round robin for null keys | Accepted |
| [0011](0011-consumer-offsets-in-checkpoint-files.md) | Consumer offsets in per-group atomic checkpoint files | Accepted |
| [0012](0012-bounded-queues-and-group-commit.md) | Bounded per-partition queues with group commit | Accepted |
| [0013](0013-blocking-io-on-virtual-threads.md) | Blocking I/O with one virtual thread per connection | Accepted |
| [0014](0014-control-plane-read-only-kafka-inspection.md) | Control plane design; read-only Kafka inspection | Accepted |
| [0015](0015-console-as-static-spa.md) | The console is a static React app served by the control plane | Accepted |
| [0016](0016-identity-sessions-api-keys-roles.md) | Identity: server-side sessions, hashed API keys and four roles | Accepted |
| [0017](0017-cluster-credentials-envelope-encryption.md) | Cluster credentials use envelope encryption with AES-256-GCM | Accepted |
| [0018](0018-tenant-isolation-and-audit-log.md) | Tenant isolation with row-level security; a hash-chained audit log | Accepted |
| [0019](0019-replay-and-dlq.md) | Replay is a planned, approved, audited job; DLQs are topics with a role | Accepted |
| [0020](0020-reliability-lab.md) | The reliability lab checks invariants from recorded effects against a sandbox | Accepted |
| [0021](0021-benchmarks-and-profiling.md) | Benchmarks with JMH and an open-loop load generator; optimise only what a profile shows | Accepted |
| [0022](0022-experimental-replication.md) | Experimental replication: Ratis controller, pull-based followers, leader epochs and a high watermark | Accepted |
| [0023](0023-diagnostics.md) | Diagnostics: a telemetry snapshot, deterministic rules, an optional model and a scored evaluation set | Accepted |
| [0024](0024-deploy-observe-harden.md) | Deploy, observe, harden: metrics and traces, a production Compose stack, one Terraform environment and a security test pass | Accepted |
| [0025](0025-public-release.md) | Public release: versioned and signed artifacts, a tested quickstart, a feedback loop and known limitations | Accepted |
| [0026](0026-workspace-guardrails.md) | Workspace guardrails: a second approver for production replays and payload visibility by role | Accepted |
| [0027](0027-ai-engineering.md) | AI engineering: a measured model baseline, a larger evaluation set, an observable model path and a regression gate | Accepted |
| [0028](0028-agent-access-mcp.md) | Agent access: a read-only MCP server, grounded fixes and human-approved actions | Accepted |
| [0029](0029-enterprise-identity-and-integrations.md) | Enterprise identity and integrations: OIDC single sign-on, a second factor, SCIM and signed webhooks | Accepted |
| [0030](0030-cause-ranking.md) | Rank causes: a finding is explained by an upstream one only where they share an object | Accepted |
| [0031](0031-account-recovery-on-the-host.md) | Account recovery is a command on the host | Accepted |
| [0032](0032-topic-creation.md) | StreamCore may create topics | Accepted |
| [0033](0033-workspace-deletion.md) | Deleting a workspace keeps its audit chain | Accepted |
| [0034](0034-value-pattern-masking.md) | Personal data is masked by value as well as by field name | Accepted |
| [0035](0035-audit-log-reading.md) | Reading the audit log: action prefixes and names resolved at read time | Accepted |
| [0036](0036-public-demo-on-aws.md) | A public demo on AWS, deployed from CloudShell | Accepted |
| [0037](0037-passkeys-as-a-second-factor.md) | Passkeys as a second factor | Accepted |
| [0038](0038-consumer-group-offset-reset.md) | Resetting consumer group offsets, by request and approval | Accepted |
