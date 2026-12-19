# ADR-0019: Replay is a planned, approved, audited job; DLQs are topics with a role

## Status
Accepted (2026-12-19). Implemented in Phase 5.

## Context
Replay is the first feature that writes to a user's Kafka cluster. Copying the wrong range, or copying to a production topic whose consumers charge cards or send emails, causes real damage (threat T-10). Users also need to look at their dead letter queues (DLQs) and send fixed events back. Until now StreamCore has been read-only (ADR-0014). That stays true for every other feature.

## Options considered
1. A "copy these offsets to that topic" button that runs at once
2. A job with a dry run, an approval step and an audit trail, executed by the control plane
3. Generate a script or CLI command for the user to run themselves

## Decision
Option 2.
- **Sandbox clusters.** A cluster has an `isSandbox` flag, set by an admin. The bundled Compose cluster is a sandbox. Replay targets a sandbox by default. A target on a non-sandbox cluster is a **production replay**.
- **Lifecycle.** `planned → approved → running → succeeded | failed | cancelled`, plus `rejected` and `expired`. A request names a source (cluster, topic, partition, offset range, optional filter) and a target (cluster, topic), with options: keep keys (default yes), keep headers (default yes), keep timestamps (default no), records per second (default 500, max 10,000), and a hard cap on records (max 1,000,000).
- **Dry run first.** Creating a job always computes a plan without writing: the record count, total bytes, the first and last offsets that match, and up to 20 redacted sample records. The plan is stored with the job; an approval refers to it.
- **Approval.** An operator may approve a sandbox replay. A production replay needs an admin and a typed confirmation (the target topic name). A job not approved within 24 hours expires. Plans are re-validated at approval: if the source range was deleted by retention, approval fails.
- **Execution.** One job runs at a time per target cluster, on a control plane worker with a database lease, renewed every 10 s. The producer uses `acks=all` and idempotence. Each replayed record gets the headers `streamcore-replay-id`, `streamcore-source` (`topic/partition/offset`) and `streamcore-replayed-at`, so consumers can recognise and de-duplicate replays. Progress (`recordsDone`, last source offset) is checkpointed every 1,000 records or 5 s. Cancel takes effect at the next record.
- **Crash recovery.** If the lease expires (the control plane died), another worker resumes from the last checkpoint. Delivery is therefore **at least once**: records after the last checkpoint may be written twice. The replay headers make that detectable, and the documentation says so plainly.
- **Idempotency.** `POST /replays` takes an `Idempotency-Key`; a repeated key returns the existing job.
- **DLQs.** A topic is treated as a DLQ when an admin marks it, or by name convention (`*.dlq`, `*-dlq`, `*.DLT`, `*-dlt`) until marked otherwise. The DLQ view is the event browser plus decoded error headers of common frameworks (for example Spring Kafka's `kafka_dlt-exception-message`, `kafka_dlt-original-topic`, `kafka_dlt-original-offset`). "Replay to the original topic" pre-fills a replay job, which is a production replay unless that cluster is a sandbox.
- **Audit.** Plan, approve, reject, start, finish, fail and cancel are audited, with source, target, counts and the approver.

## Reasons
- A dry run shows exactly what will be written before anything is.
- Separating request and approval makes the dangerous case slow and explicit without blocking the common sandbox case.
- Exactly-once across clusters would need transactions spanning two clusters, which Kafka does not offer; honest at-least-once with markers is better than a false promise.

## Trade-offs
- One running job per target cluster limits throughput; a replay is a repair tool, not a migration tool.
- No transformation of records during replay. Editing payloads is a different, riskier feature.
- No four-eyes rule (requester ≠ approver) yet; it can become a workspace setting.

## Validation
Integration tests against real Kafka: dry-run accuracy, sandbox default, production replay refused without admin and confirmation, rate limit, cancel, resume after a simulated crash with at most the records after the last checkpoint duplicated, idempotency key, audit entries, and that no other feature writes to Kafka.

## Revisit when
Users need record transformation, scheduled replays or a four-eyes rule.
