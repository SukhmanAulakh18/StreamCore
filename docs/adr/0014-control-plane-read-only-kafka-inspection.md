# ADR-0014: Control plane design and read-only Kafka inspection

## Status
Accepted (2026-12-19). Implemented in Phase 3.

## Context
Phase 3 adds the first product surface: a control plane that registers Kafka clusters and shows their topics, events and consumer lag. It runs locally for a single user; accounts arrive in Phase 4. Two constraints shape it. The tool must never change the user's Kafka cluster as a side effect of looking at it. And the API must not break when workspaces and roles arrive.

## Options considered
1. Read events through a consumer group, so offsets are tracked for us
2. Read events with an assigned consumer that has no group and never commits
3. Talk to Kafka only through the AdminClient, plus an assigned consumer for events

For the API shape:
1. `/api/v1/clusters` now, `/api/v1/workspaces/{ws}/clusters` later
2. `/api/v1/workspaces/{ws}/...` now, with one fixed workspace `local`

## Decision
- **Read-only access.** Metadata, groups and offsets come from the Kafka `Admin` client, using only `list*` and `describe*` calls. Events are read by a `KafkaConsumer` with no `group.id`, `enable.auto.commit=false`, `assign()` and `seek()`. Nothing in the control plane creates topics, commits offsets or produces records to a registered cluster.
- **Workspace-scoped paths from day one.** Every resource lives under `/api/v1/workspaces/{ws}`. Phase 3 has exactly one workspace, `local`; any other value gets 404. Phase 4 adds the rest without moving any path.
- **Contract first.** `docs/api/openapi.yaml` is written before the code and is the source of truth; a test checks the running app serves every path in it.
- **Persistence.** PostgreSQL 17 with Flyway migrations, accessed through Spring's `JdbcClient` with parameterised SQL only (threat T-5). PostgreSQL holds metadata only, never event payloads (ADR-0005, T-9).
- **Bounded work per request (T-8).** Event pages hold at most 200 records, a scan reads at most 10,000 records, previews are truncated (4 KiB by default) and every Kafka call has a timeout.
- **Redaction before display and before filtering (T-9).** JSON values whose field names match a deny list are replaced with `"[REDACTED]"`. Filters match the redacted text, so a filter cannot be used to probe a hidden value.
- **SSRF guard (T-2).** Bootstrap servers must match an operator-configured host allowlist (`streamcore.clusters.allowed-hosts`); the default allows only `localhost`, `127.0.0.1` and the Compose service name `kafka`.
- **Security protocols.** Phase 3 supports `PLAINTEXT` only. SASL and TLS need stored credentials, which need envelope encryption (T-3); they arrive in Phase 4.

## Reasons
- A consumer group would appear in the user's cluster, show up in their monitoring and could hold partitions; assigned reads leave no trace.
- Moving every path later would break every client and the console.
- Plain SQL through `JdbcClient` keeps the queries visible and reviewable; the schema is small.

## Trade-offs
- No SASL or TLS clusters in Phase 3, so only local or unsecured clusters work until Phase 4.
- An assigned consumer per request costs a connection setup; a small pool can be added if measurements show it matters.
- The `local` workspace is a placeholder in every URL until Phase 4.

## Validation
Testcontainers integration tests against real Kafka and PostgreSQL, including a test that the cluster's consumer groups and topics are unchanged after browsing.

## Revisit when
Phase 4 adds accounts, credentials and further security protocols.
