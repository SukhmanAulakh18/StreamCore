# StreamCore architecture

Status: Phase 0 design. Only `engine/` exists in code today. Every other box below is planned and is built in the phase named in `plan/roadmap.md`.

## System context

```mermaid
flowchart LR
  dev[Developer<br/>browser / CLI] --> web[Console<br/>React SPA]
  dev --> cli[StreamCore CLI]
  web --> cp[Control plane<br/>Spring Boot · REST/OpenAPI · SSE]
  cli --> cp
  cp --> pg[(PostgreSQL<br/>metadata only)]
  cp --> connect[Connect<br/>official Kafka clients]
  connect --> kafka[(User's Apache Kafka 4.x)]
  connect --> sandbox[(Sandbox Kafka<br/>synthetic data)]
  cp --> lab[Lab runner<br/>experiments]
  lab --> sandbox
  lab --> engine[Experimental engine<br/>Java broker]
  cp --> diag[Diagnostics<br/>rules → optional LLM]
  cp -.metrics/traces.-> obs[Prometheus · Grafana · OpenTelemetry]
```

## Two engines, kept apart (ADR-0002)
| | **StreamCore Engine** | **StreamCore Connect** |
|---|---|---|
| Purpose | Learn and show how a log-based broker works | Real user workloads |
| Data plane | Custom Java log, own protocol | Apache Kafka through the official clients |
| Claims | Experimental. Not production-ready, not Kafka-compatible | Inherits Kafka's guarantees |
| Used by | Lab experiments, benchmarks, docs | Console, replay, DLQ, lag |

User traffic never goes through the experimental engine.

## Control plane vs data plane
- **Data plane:** moves events (Kafka brokers, the engine's log). It is latency-critical, and StreamCore never adds work to Kafka's own data path.
- **Control plane:** the Spring Boot app, which stores metadata, authorizes actions, schedules replays and experiments, and serves the UI. It reads from Kafka like any other consumer, with bounded fetch sizes.
- **Observability** runs asynchronously and off the hot path: metrics are scraped, traces are sampled.

## Engine internals (Phases 1–2)

```mermaid
flowchart TB
  client[Client] -->|framed binary protocol v1| net[Network layer<br/>bounded connections, timeouts]
  net --> q[Bounded request queue<br/>backpressure: reject when full]
  q --> part[Partition router<br/>hash key mod N]
  part --> p0[Partition 0<br/>Log]
  part --> p1[Partition 1<br/>Log]
  p0 --> seg[Segments<br/>.log + sparse .index]
  net --> offs[Consumer offset store<br/>a compacted internal log]
```
Phase 1 (done) is a single `Log`: one partition's directory of segments. See `engine/storage-format.md`.

## Deployment shapes
1. **Local or self-hosted (v0.1):** Docker Compose runs `web`, `control-plane`, `postgres`, `kafka` (KRaft, single node) and an optional `engine`.
2. **Public site:** static docs plus a sandbox instance that has no user-supplied cluster connections.
3. **Later:** a container platform with Terraform, plus an outbound **connector agent** inside the customer's network for private clusters (ADR-0007).

## Cross-cutting rules
- Bounded everything: queue sizes, request sizes, page sizes, payload preview bytes, experiment duration and event counts.
- Every mutation is idempotent where it can be retried (replay jobs keyed by a client-supplied id).
- APIs are versioned (`/api/v1`); storage formats are versioned (record `magic`).
- An architecture decision is recorded in `docs/adr/` before it is implemented.
