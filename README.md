<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/brand/hero-dark.svg">
  <img alt="StreamCore: see inside Kafka topics, recover failed events safely, prove how your consumers behave before production does" src="docs/assets/brand/hero-light.svg" width="100%">
</picture>

<br>

[Why](#why-streamcore) · [What you get](#what-you-get) · [Tour](#product-tour) · [Architecture](#architecture) · [Engineering](#engineering-highlights) · [Quick start](#quick-start) · [Docs](#documentation)

[![CI](https://github.com/SukhmanAulakh18/StreamCore/actions/workflows/ci.yml/badge.svg)](https://github.com/SukhmanAulakh18/StreamCore/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
![Java 21](https://img.shields.io/badge/Java-21-orange.svg)
![React 19](https://img.shields.io/badge/React-19-61dafb.svg)

</div>

> [!NOTE]
> **Status:** Phases 0 to 9 are complete, including experimental replication, rule-based diagnostics and a one-host production stack. The engine is experimental: not production-ready and not Kafka-compatible. The latest release is [0.3.0](https://github.com/SukhmanAulakh18/StreamCore/releases/tag/v0.3.0). See the [known limitations](docs/known-limitations.md) and the [roadmap](#roadmap).

### At a glance

| Inspect | Recover | Prove | Measured |
|:---:|:---:|:---:|:---:|
| Topics, partitions and consumer lag, inspected read-only | Dry-run, approved, audited replay of dead letter queues | **9** fault experiments against **7** seeded bugs | **6.4x** faster log scan after a profile-led fix ([method](docs/benchmarks/results/2026-12-20-read-path-optimisation.md)) |

## Why StreamCore

Teams that run event-driven systems on Kafka hit the same three problems.

- **Opacity.** It is hard to see what is inside a topic, or why a consumer is falling behind. People piece the answer together from command-line tools, a generic UI and ad-hoc scripts.
- **Risky recovery.** Failed events land in a dead letter queue, and replaying them can repeat a real side effect, such as charging a customer twice.
- **Untested behaviour.** Nobody knows how a consumer copes with duplicate, late or out-of-order events, or a failing dependency, until production shows them.

StreamCore addresses each one in a single self-hosted tool. It is a console and control plane for real Kafka clusters, plus a reliability lab that tests consumers against injected faults.

## What you get

| Capability | What it does |
|---|---|
| **Inspect** | Browse topics, partitions and configuration. Read events with sensitive fields redacted. Watch consumer group lag live. |
| **Recover** | Find failed events in dead letter queues. Replay them with a dry run, an approval step and an audit entry. Reset a stopped consumer group's offsets the same way. |
| **Diagnose** | Ask why a cluster is unhealthy. Rules report each finding with the offsets and metadata behind it. An optional model, off by default, adds hypotheses labelled as unverified. |
| **Prove** | Run 9 fault experiments against a sample consumer and get a report of invariants passed or failed, with the evidence behind each. |
| **Self-host** | Run on one host behind HTTPS with file secrets, encrypted backups and a tested restore, metrics, traces and alerts. Script it with access tokens, the CLI or the Java client. Terraform for AWS is included, checked but never applied by the project. |
| **Secure by default** | Read-only inspection of your Kafka clusters (writes only to create a topic, replay, reset offsets or run a sandbox lab, on request), tenant isolation, encrypted cluster credentials and a hash-chained audit log. |
| **Learn** | An experimental engine built from first principles: durable log, partitions, group commit, wire protocol. Benchmarks are published with their environment. |

## Who it is for

| If you are | You get |
|---|---|
| A platform or SRE team | One place to see topic health and consumer lag, without shell access to the brokers. |
| A backend team that owns consumers | A way to find a failed event and replay it without guessing what it will touch. |
| An engineering leader | Evidence about how a service behaves under faults, before approving a risky change. |
| A student or learner | A broker whose internals are readable, documented and tested. |

## How it is different

1. **Safe by default.** Inspection is read-only; StreamCore writes to Kafka only to create a topic, run an approved replay or offset reset, or run a sandbox lab experiment, when you ask. Replay targets sandbox clusters first. A production replay needs an admin and the exact topic name typed in.
2. **Evidence over claims.** The lab judges invariants from the effects a run recorded, not from what the consumer says about itself. Every benchmark publishes its hardware, JVM flags and method.
3. **Self-hosted and open.** Apache-2.0, started with `docker compose up`. Your data stays in your infrastructure.

## Product tour

The console, from finding a failure to proving the fix. Screenshots use demo data.

### 1. Inspect a topic

Partitions, in-sync replicas, and a skew figure that shows when one partition carries more than its share.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/screenshots/topic-dark.png">
  <img alt="Topic page showing six partitions, a partition skew of 1.55x and one under-replicated partition" src="docs/assets/screenshots/topic-light.png" width="100%">
</picture>

### 2. Watch consumer lag

Which members own which partitions, and which partition holds most of the lag.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/screenshots/group-dark.png">
  <img alt="Consumer group page with members, assignments and per-partition lag" src="docs/assets/screenshots/group-light.png" width="100%">
</picture>

### 3. Find out why an event is in the dead letter queue

The error, the exception and the original topic, partition and offset.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/screenshots/dlq-event-dark.png">
  <img alt="Event details panel explaining why an event is in a dead letter queue" src="docs/assets/screenshots/dlq-event-light.png" width="100%">
</picture>

### 4. Plan a replay

A production target is flagged, shows a redacted sample, and cannot be approved without an admin typing the topic name.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/screenshots/replay-prod-dark.png">
  <img alt="Replay plan for a production target with a typed confirmation field" src="docs/assets/screenshots/replay-prod-light.png" width="100%">
</picture>

### 5. Prove the behaviour

A lab run shows which invariants failed, the evidence, and the environment it ran in.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/screenshots/lab-run-dark.png">
  <img alt="Lab run where the no_loss and bounded_latency invariants fail, each with evidence" src="docs/assets/screenshots/lab-run-light.png" width="100%">
</picture>

## Overview

StreamCore has two halves that are kept apart on purpose ([ADR-0002](docs/adr/0002-separate-experimental-engine-from-kafka.md)).

- **The engine** is a Java log-based broker written to learn how brokers work: a durable segmented log, partitions, consumer offsets, group commit with backpressure, a binary wire protocol and a TCP server.
- **The control plane, console and reliability lab** work with real Apache Kafka through the official clients.

> [!IMPORTANT]
> The engine is experimental. It is not production-ready and it is not Kafka-compatible. User traffic never goes through it.

## Architecture

```mermaid
flowchart LR
  subgraph tools ["Tools for Apache Kafka workloads"]
    direction TB
    user["Browser"] --> console["Console<br/>React SPA"]
    console --> cp["Control plane<br/>Spring Boot, REST, SSE"]
    cp --> pg[("PostgreSQL<br/>metadata, audit log")]
    cp -- "reads; writes on request" --> kafka[("Your Kafka clusters")]
    cp -- "approved replays" --> sandbox[("Sandbox Kafka")]
    cp --> lab["Reliability lab<br/>9 experiments"]
    lab --> sandbox
    lab --> sample["Sample consumer<br/>seeded bugs"]
  end
  subgraph engine ["Experimental engine: replicated, not Kafka-compatible"]
    direction TB
    client["Engine clients<br/>wire protocol v2"] --> leader["Partition leader"]
    f1["Follower"] -. "replica fetch" .-> leader
    f2["Follower"] -. "replica fetch" .-> leader
    ratis["Ratis controller<br/>leaders, epochs, ISR"] --- leader
    ratis --- f1
    ratis --- f2
  end
```

The control plane stores metadata in PostgreSQL and never writes to a customer cluster. Replay and the lab write only to clusters marked as sandbox. Full design: [ARCHITECTURE.md](docs/architecture/ARCHITECTURE.md).

## Engineering highlights

Each item states the problem, the decision and the evidence.

### A durable log with explicit failure rules

**Problem.** A broker that acknowledges a write must still have it after a crash, and must notice damage rather than serve it.
**Decision.** An append-only log of segments ([ADR-0001](docs/adr/0001-append-only-segmented-log.md)). Every record carries a CRC32C that is checked on read and on recovery. Each segment has a sparse offset index searched with binary search. On restart, a torn or corrupt tail of the active segment is truncated; damage anywhere else, or a gap between segments, fails loudly ([ADR-0008](docs/adr/0008-recovery-truncate-tail-fail-elsewhere.md)). Durability is a named policy, not an accident ([ADR-0006](docs/adr/0006-explicit-flush-policies.md)):

| Policy | `append` returns after | Survives process crash | Survives OS crash or power loss |
|---|---|---|---|
| `EVERY_APPEND` (default) | write and `fdatasync` | yes | yes, on Linux, if the drive honours flushes |
| `OS_PAGE_CACHE` | write to the page cache | yes | no: recent acknowledged records can be lost |

**Evidence.** `RecoveryTest`, `CrashRecoveryTest` (a child process is killed with `kill -9` during appends; every acknowledged record survives under `EVERY_APPEND`), and `LogPropertyTest`, a model-based test that found a real read bug. See [storage format](docs/engine/storage-format.md) and [lesson 01](docs/learning/01-durable-log.md). Durability claims are made for Linux only.

### Group commit and backpressure

**Problem.** One fsync per record caps throughput, and an unbounded queue turns overload into memory exhaustion.
**Decision.** A bounded write queue per partition. One fsync covers every producer waiting in the queue. A full queue rejects with a retriable error. If an fsync fails, the partition stops accepting writes (fail-stop) instead of acknowledging data it may not have ([ADR-0012](docs/adr/0012-bounded-queues-and-group-commit.md)).
**Evidence.** `PartitionWriterTest` covers deterministic overload, group commit, fail-stop and close. `BrokerProduceTest` covers the broker path. See the [write path](docs/engine/write-path.md).

### Measured optimisation

**Problem.** Performance work that is not tied to a profile tends to optimise the wrong thing.
**Decision.** The rule in [ADR-0021](docs/adr/0021-benchmarks-and-profiling.md): optimise only what a profile shows, run the same benchmark before and after, keep the correctness tests unchanged, and publish the environment with every number. A JFR profile showed the segment read path spending almost all of its time in `pread` system calls, one pair per record. The change reads one chunk per call and parses whole records from it.
**Evidence.** On a shared 4-vCPU cloud VM (JMH, 2 forks, 99.9% error margins), all rows outside the error bars. Unit: operations per second, where one operation is a scan of a 64 MiB log, except `randomRead`, where it is one record.

| Benchmark | Before | After | After / before |
|---|---|---|---|
| Log scan, 100 B records | 3.196 ± 0.371 | 20.466 ± 1.159 | 6.4x |
| Log scan, 1 KiB records | 12.853 ± 1.947 | 26.963 ± 2.201 | 2.1x |
| Random single-record read | 92,832 ± 6,893 | 321,416 ± 20,767 | 3.5x |

Two unchanged reference readers stayed within error before and after, as a control that the machine had not drifted. Full method, profiles and what was not measured: [read path optimisation](docs/benchmarks/results/2026-12-20-read-path-optimisation.md).

### Latency without coordinated omission

**Problem.** A load tool that waits for each reply before sending the next request stops generating load exactly when the system is slow, so it hides the queueing delay that users experience.
**Decision.** An open-loop load generator ([`loadgen/`](loadgen/)) sends on a fixed schedule and measures from the intended send time. It records both views in HdrHistogram and flags a run as saturated when the achieved rate falls behind the target.
**Evidence.** Produce workload on a shared 4-vCPU cloud VM, with the generator and the server on the same CPUs, one 60 s run per rate. Latency in microseconds:

| Target rate | Histogram | p50 | p99 | p99.9 |
|---|---|---|---|---|
| 5,000 req/s | corrected | 175 | 385 | 28,191 |
| 5,000 req/s | uncorrected | 101 | 210 | 828 |
| 40,000 req/s (saturated) | corrected | 11,485,183 | 18,808,831 | 18,923,519 |
| 40,000 req/s (saturated) | uncorrected | 122 | 274 | 676 |

At 40,000 req/s the uncorrected p99 looks healthy while requests wait seconds behind the schedule. These numbers describe one engine on one machine on one day. Full results: [load generator results](docs/benchmarks/results/2026-12-20-sandbox-vm-loadgen.md).

### Safe replay and dead letter queues

**Problem.** Replaying failed events can repeat real side effects such as payments or emails.
**Decision.** Replay is a planned, approved, audited job ([ADR-0019](docs/adr/0019-replay-and-dlq.md)). A dry run computes the plan and writes nothing. Sandbox clusters are the default target. A production target needs the admin role and a typed confirmation of the target topic. Delivery is at-least-once, and every replayed record carries a `streamcore-replay` header so consumers can recognise it. Each state change is written to the audit log.
**Evidence.** `ReplayApiTest` covers an operator refused on a production target and an admin refused with a missing or wrong confirmation. See the [replay lifecycle](docs/control-plane/README.md#sandbox-clusters-dlqs-and-replay-milestone-51-adr-0019).

### Reliability lab

**Problem.** Teams discover how their consumers handle duplicates, delay or overload in production.
**Decision.** The lab ([ADR-0020](docs/adr/0020-reliability-lab.md)) runs 9 experiments (`duplicate`, `delay`, `reorder`, `invalid_schema`, `slow_consumer`, `consumer_crash`, `dependency_failure`, `burst`, `saturation`) against a sample order processor with 7 seeded bugs. Invariants such as `no_loss`, `no_duplicates` and `per_key_order` are judged from the effects the run recorded, not from what the consumer reports about itself.
**Evidence.** `LabGateTest` is the gate: each experiment must fail its invariant with evidence when the matching bug is present, and pass every invariant when no bug is. An experiment that cannot fail is not testing anything. See the [lab guide](docs/lab/README.md).

### Security baseline

The threat model ([T-1 to T-22](docs/security/threat-model.md)) names each risk and its control. The [December 2026 review](docs/security/review-2026-12.md) maps each control to the test or scan that verifies it and lists five open gaps.

| Threat | Control | Decision |
|---|---|---|
| T-1 Cross-tenant access | Every query is scoped by the workspace of the authenticated principal; PostgreSQL row-level security is a second layer | [ADR-0018](docs/adr/0018-tenant-isolation-and-audit-log.md) |
| T-3 Credential exposure | Cluster credentials use envelope encryption with AES-256-GCM, are write-only through the API, and are masked in logs | [ADR-0017](docs/adr/0017-cluster-credentials-envelope-encryption.md) |
| T-6 XSS from event payloads | Payloads render as text only, under a strict Content Security Policy | [ADR-0015](docs/adr/0015-console-as-static-spa.md) |
| T-7 CSRF | Same-site cookies and CSRF tokens for cookie sessions; API keys travel only in headers | [ADR-0016](docs/adr/0016-identity-sessions-api-keys-roles.md) |
| T-10 Unsafe replay | Sandbox default, admin plus typed confirmation for production, dry run, audit entry | [ADR-0019](docs/adr/0019-replay-and-dlq.md) |
| T-13 Audit tampering | Append-only table, hash-chained entries, no update or delete for the application role | [ADR-0018](docs/adr/0018-tenant-isolation-and-audit-log.md) |

### Replication under injected faults

**Problem.** A replicated log must not lose an acknowledged write when the leader dies, and must not let a stale leader or a lagging replica serve data the majority never agreed on.
**Decision.** The design in [ADR-0022](docs/adr/0022-experimental-replication.md): a Raft group (Apache Ratis) holds cluster metadata, including each partition's leader, leader epoch and in-sync replica set (ISR). Followers pull data from the leader. The high watermark is the lowest log end offset in the ISR, and consumers read only below it.

```mermaid
sequenceDiagram
  participant P as Producer
  participant L as Leader
  participant F1 as Follower 1
  participant F2 as Follower 2
  P->>L: produce (acks=all, leader epoch)
  L->>L: append and fsync
  F1->>L: REPLICA_FETCH (log end offset)
  L-->>F1: records and high watermark
  F2->>L: REPLICA_FETCH (log end offset)
  L-->>F2: records and high watermark
  L->>L: high watermark advances
  L-->>P: ack
```

A leader that is partitioned from the majority cannot acknowledge: removing a slow follower from the ISR is a request to the Raft controller, and only a committed change takes effect, so the old leader cannot advance its high watermark past what the ISR holds. A new leader's epoch fences the old one, and a returning replica truncates any divergent suffix before it fetches again.

**Evidence.** A seeded fault test runs producers and consumers on a 3-node cluster while a nemesis kills followers, leaders and the controller, cuts Raft links, stalls fetches and slows disks. An offline checker then compares the history with every replica's log. Across 320 seeds and 1,565 injected faults it found no violation: all 113,404 acknowledged `acks=all` records were in the final log, offsets were contiguous, and replicas were byte-identical up to the high watermark. `acks=1` writes can be lost, as designed (5.3% in the same runs). One earlier run had a restarted follower that did not catch up in time; it has not reproduced and is still open. The tolerated and not tolerated faults, all numbers and the test environment are in [faults.md](docs/engine/faults.md); the design details are in [replication.md](docs/engine/replication.md).

### Diagnostics you can check

**Problem.** A diagnosis tool that guesses is worse than none: on call, a confident wrong answer costs more time than no answer.
**Decision.** Rules come first ([ADR-0023](docs/adr/0023-diagnostics.md)). A report takes two samples of the cluster, 15 seconds apart, with no payloads, keys or credentials. Pure rules turn them into findings, each citing the offsets or metadata it relied on. An optional model, off by default, reads only that stored snapshot through three read-only tools. Its evidence is checked against the snapshot, cluster names are fenced as untrusted data, and its answer is labelled "Model-generated, unverified". A model failure never fails the report.
**Evidence.** 60 incidents with known causes score the rules in every build, and CI fails if a score drops: 54 synthetic, and 6 captured from real lab runs on Kafka while an experiment caused a known fault. On that set the rules find the main cause in 0.926 of cases, with cause precision 1.000, raise no false alarms on healthy clusters and are fooled by none of the 11 prompt-injection cases. The lab cases found a wrong cause the synthetic set never showed: a slow consumer was also reported as stuck. It was recorded as a known miss and fixed later, when the demo stack showed the same. The set caught one real false positive, lag growth on a busy topic, which was fixed by scaling the rule with throughput. The rules miss causes they do not encode (0 of 3 out-of-scope cases) and in mixed incidents they rank causes only where the findings share an object, on a few synthetic cases mostly written with that ranking. No model results are published: the model has not been evaluated with an API key. See the [evaluation](docs/diagnostics/evaluation.md).

## Quick start

You need Git and Docker with Compose v2.

```bash
git clone https://github.com/SukhmanAulakh18/StreamCore.git
cd StreamCore
docker compose up -d --build --wait
```

Open <http://localhost:8080> and register. The first account owns the workspace `local`, where a demo cluster with topics, consumer groups and lag is already registered.

No Docker? [GitHub Codespaces](docs/deploy/codespaces.md) runs the same stack in the browser from the release images, with nothing to install.

The [quickstart](docs/quickstart.md) has the full path: what you need, what to expect at each step, connecting your own cluster and troubleshooting.

### Build and run the engine

Prerequisites: JDK 21 and Git; Docker as well for the control-plane tests. Gradle comes from the wrapper.

```bash
./gradlew build
./gradlew :engine:run --args="/tmp/streamcore-demo 10000"
```

The demo appends records, reopens the log (which runs recovery), verifies checksums and reads everything back. It is a smoke test, not a benchmark. Setup notes for macOS and Windows: [docs/setup.md](docs/setup.md).

The engine server has no authentication and no TLS, and binds to `127.0.0.1` by default. Do not expose it to an untrusted network ([server guide](docs/engine/server.md)).

```bash
./gradlew :engine:runServer -PserverArgs="--data-dir /tmp/sc --port 7171"
```

## Repository layout

```text
engine/           durable log, broker, wire protocol, TCP server, client
control-plane/    Spring Boot API, Flyway migrations, Kafka inspection, replay
console/          React + Vite web console
demo-producer/    demo workload for the Compose stack
lab/              reliability lab library and the streamcore-lab CLI
lab-sample/       sample order processor with seeded bugs (the lab's system under test)
bench/            JMH microbenchmarks
loadgen/          open-loop load generator with HdrHistogram
e2e/              Playwright gate test
deploy/           PostgreSQL initialisation for the Compose stack
scripts/          gate and benchmark helper scripts
docs/             product, architecture, ADRs, security, engine, lab, benchmarks, plan
docker-compose.yml  local stack: Kafka, PostgreSQL, control plane, demo producer
```

## Documentation

| Topic | Documents |
|---|---|
| Product | [PRD](docs/product/PRD.md) |
| Architecture | [Architecture](docs/architecture/ARCHITECTURE.md), [technology selection](docs/architecture/technology.md), [data model and API](docs/architecture/data-model-and-api.md) |
| Decisions | [ADR index](docs/adr/README.md) (ADR-0001 to ADR-0029) |
| Engine | [Storage format](docs/engine/storage-format.md), [write path](docs/engine/write-path.md), [consumer offsets](docs/engine/consumer-offsets.md), [wire protocol](docs/engine/protocol.md), [server and client](docs/engine/server.md) |
| Control plane and console | [Control plane](docs/control-plane/README.md), [OpenAPI](docs/api/openapi.yaml), [console](docs/console/README.md), [Docker Compose](docs/deploy/compose.md), [demo producer](demo-producer/README.md) |
| Reliability lab | [Lab guide](docs/lab/README.md) |
| Diagnostics | [Rules and API](docs/diagnostics/README.md), [evaluation](docs/diagnostics/evaluation.md) |
| Deploy and operate | [Production stack](docs/deploy/production.md), [observability](docs/deploy/observability.md), [AWS](docs/deploy/aws.md), [Codespaces](docs/deploy/codespaces.md), [public demo on AWS](docs/runbooks/public-demo.md), [runbooks](docs/runbooks/README.md) |
| API and CLI | [API reference](docs/api/README.md) (the running app serves its OpenAPI file at `/openapi.yaml`), [CLI](docs/cli/README.md) |
| Benchmarks | [Method](docs/benchmarks/README.md), [all results](docs/benchmarks/results.md) |
| Security | [Threat model](docs/security/threat-model.md), [review 2026-12](docs/security/review-2026-12.md), [scan results](docs/security/scan-results.md), [SECURITY.md](SECURITY.md) |
| Plan and review | [Roadmap](docs/plan/roadmap.md), [Audit](docs/AUDIT.md) |
| Learning | [Curriculum](docs/learning/curriculum.md), [Lesson 01: the durable log](docs/learning/01-durable-log.md) |
| Getting started | [Quickstart](docs/quickstart.md), [known limitations](docs/known-limitations.md), [testing StreamCore](docs/testers/README.md) |
| Setup | [Local setup](docs/setup.md) |

## Roadmap

A phase is done only when its software works end to end, its tests pass in CI and its docs are updated. Details and acceptance criteria: [roadmap.md](docs/plan/roadmap.md).

| Phase | Goal | Status |
|---|---|---|
| 0 | Requirements, threat model, decisions | ✅ |
| 1 | Single-node durable log | ✅ |
| 2 | Concurrency, partitions, networking | ✅ |
| 3 | Local console and read-only Kafka inspection | ✅ |
| 4 | Accounts, workspaces, security baseline | ✅ |
| 5 | Reliability lab, replay, dead letter queue | ✅ |
| 6 | Benchmarks, profiling, measured optimisation | ✅ |
| 7 | Experimental replication | ✅ |
| 8 | Diagnostics (rules first, optional LLM later) | ✅ |
| 9 | Deploy, observe, harden | ✅ |
| 10 | Public release and iteration | 🟡 |
| 11 | AI engineering | 🟡 |
| 12 | Enterprise identity and integrations | ⬜ |

## Design principles

- **Correctness before performance.** Invariants are tested before anything is optimised.
- **No fabricated metrics.** A number comes from a measurement with its environment, or it is labelled as demonstration data.
- **Decisions recorded as ADRs.** A decision is written down before it is implemented.
- **Invariants are tested.** Delivery guarantees, recovery rules and lab experiments each have a test that fails when the property breaks.
- **Bounded resources.** Queues, requests, pages and experiments have limits.
- **Self-hosted first.** No vendor lock-in.

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.

## Security

Report vulnerabilities as described in [SECURITY.md](SECURITY.md). The design-level analysis is in the [threat model](docs/security/threat-model.md).

## License

Copyright 2026 Sukhmanpreet Singh Aulakh. Licensed under the [Apache License 2.0](LICENSE); see also [NOTICE](NOTICE).

Apache Kafka, Kafka and the Kafka logo are trademarks of the Apache Software Foundation. StreamCore is an independent project, not affiliated with or endorsed by the ASF.
