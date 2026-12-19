# StreamCore product requirements (v0.1)

## Problem
Teams that run event-driven systems on Kafka struggle to answer basic questions quickly: *Why is this consumer behind? Which events failed, and can I safely replay them? What happens to my service if events arrive twice, late or out of order?* Today they piece together CLI tools, a generic Kafka UI and ad-hoc scripts, and they reproduce failures in production by accident.

## Who it is for
| Persona | Needs |
|---|---|
| **Backend engineer** on an event-driven service | Inspect topics and events, see consumer lag, find and replay failed events safely |
| **Startup or small platform team** without a dedicated Kafka team | Self-hosted, cheap, understandable; no vendor lock-in |
| **Student or learner** | A real broker whose internals are readable and documented, plus experiments that show what delivery guarantees mean |

## Product principles
1. Never show invented numbers. A metric comes from a backend, or is labelled as demonstration data.
2. Read-only by default. Every change (publish, offset reset, replay) is explicit, authorized, confirmed and audited.
3. Safe by construction. Replay and fault experiments target sandboxes unless a user deliberately chooses otherwise.
4. Explain, don't just display. Each screen links to the concept it shows.

## v0.1 scope (Phases 0–5 plus rule-based diagnostics)
**In scope**
- **Engine (learning artifact):** single-node durable log, partitions, a simple network protocol and consumer offsets, with documented guarantees.
- **Connect:** register a Kafka 4.x cluster (self-hosted, credentials encrypted at rest); browse topics, partitions and configuration; browse events with paging and filters; list consumer groups with per-partition lag.
- **Failed events and replay:** a dead letter queue (DLQ) view; replay a selected range to a chosen **sandbox** topic, with a dry-run preview, confirmation and an audit entry.
- **Lab:** run predefined experiments (duplicates, delays, slow consumer, burst, invalid schema) against a local sandbox, and get a report of invariants passed or failed and measured results.
- **Diagnostics (rules only):** deterministic checks such as lag growing while throughput is flat, rebalance storms and DLQ spikes, each citing the metrics behind it.
- **Console:** the pages needed for the above, plus login, workspaces, API keys, audit history and system health.
- **Install:** `docker compose up` brings everything up locally.

**Out of scope for v0.1:** the LLM assistant, replication, the hosted multi-tenant connection to private clusters, the SDK beyond a CLI, Kubernetes, multi-region, and enterprise SSO.

## Success measures
Each is measured, never estimated.
- A new user goes from `git clone` to seeing their topics and consumer lag in **under 15 minutes**, measured with 5 external testers.
- Replay cannot reach a non-sandbox topic without an explicit override and an audit record (automated test).
- The Lab finds at least one injected bug in a deliberately buggy sample consumer for each experiment type (automated test).
- Engine invariants (monotonic offsets, partition ordering, recovery, checksums) hold under the property and crash tests in CI.

## Non-goals
- Replacing Kafka, or claiming production readiness or Kafka compatibility for the experimental engine.
- Being a general observability platform. StreamCore exports to Prometheus, Grafana and OpenTelemetry instead of re-implementing them.

## Open questions
- Which schema formats do early users actually need beyond JSON Schema (Avro, Protobuf)?
- Is a CLI-first lab enough for early users, or is the UI essential from day one?
