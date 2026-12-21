# StreamCore

**Understand, test and debug event-streaming systems.**

StreamCore is an experimental Java streaming engine for learning how brokers work. It is also, as planned work, a set of tools for real Apache Kafka® workloads: topic and event inspection, consumer lag, safe replay of failed events, and a reliability lab for testing how your services behave when events are duplicated, late or out of order.

[![CI](https://github.com/SukhmanAulakh18/streamcore/actions/workflows/ci.yml/badge.svg)](https://github.com/SukhmanAulakh18/streamcore/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
![Java](https://img.shields.io/badge/Java-21-orange.svg)
![Status](https://img.shields.io/badge/status-experimental-yellow.svg)

> **Status.** Phases 0 to 6 are complete: design, the single-node durable log, partitions with consumer offsets, group commit with backpressure, a TCP server with a wire protocol, and a local console with read-only Kafka inspection that runs with `docker compose up`, plus accounts, workspaces, roles, API keys, encrypted cluster credentials and a hash-chained audit log, and a reliability lab with replay and dead letter queues: nine experiments against a sample consumer with seeded bugs, and approved, audited replay jobs that target sandbox clusters by default. The engine is experimental. Phase 6 added JMH benchmarks, an open-loop load generator and a first profile-backed optimisation, with every result published alongside its environment. Everything after Phase 6 is planned.
> The engine is experimental. It is not production-ready and it is not Kafka-compatible.

## Why StreamCore

Teams that run event-driven systems on Kafka struggle to answer basic questions quickly. Today they piece together CLI tools, a generic UI and ad-hoc scripts.

- Why is this consumer behind?
- Which events failed, and can I replay them safely?
- What happens to my service if events arrive twice, late or out of order?
- How does a log-based broker actually work inside?

Who it is for:

- **Backend engineers** on an event-driven service: inspect topics, see lag, find and replay failed events.
- **Small platform teams** without a dedicated Kafka team: self-hosted, cheap, understandable, no vendor lock-in.
- **Students and learners**: a real broker with readable, documented internals, plus experiments that show what delivery guarantees mean.

## What works today

The `engine/` module contains a single-node, durable, append-only log, a broker on top of it with partitions and consumer offsets, and an experimental TCP server. It is the foundation for everything else.

| Feature | How | Verified by |
|---|---|---|
| Binary record format v1 | Length-prefixed records with a CRC32C over every byte after the checksum; unknown versions are rejected | `RecordFormatTest` |
| Monotonic offsets | Offsets start at 0 and increase by exactly 1 | `LogTest` |
| Batch append | One write and at most one fsync per segment touched; a batch is validated before anything is written | `LogTest` |
| Segment rotation | The active segment rolls by size; sealed segments are always flushed first | `LogTest` |
| Sparse index | A sparse offset index per segment, searched with binary search | `LogTest` |
| Crash recovery | A torn or corrupt tail of the active segment is truncated; sealed-segment damage and segment gaps fail loudly; a stale index is rebuilt | `RecoveryTest` |
| Retention | By total size and by age; the active segment is never deleted | `RetentionTest` |
| Flush policies | `EVERY_APPEND` and `OS_PAGE_CACHE`, chosen explicitly | `LogTest` |
| Concurrent readers and writers | 4 writers and 2 readers: unique contiguous offsets, per-writer order, no partial reads | `ConcurrencyTest` |
| Model-based testing | Random append, batch, reopen and read sequences compared with an in-memory list | `LogPropertyTest` |
| Topics and partitions | A key maps to a stable partition by CRC32C; null keys round-robin; offsets are local to each partition | `BrokerTest`, `PartitionerTest` |
| Consumer offsets | Per-group commits stored in atomic checkpoint files; commits survive a restart | `ConsumerOffsetsTest`, `DeliverySemanticsTest` |
| Group commit with backpressure | A bounded write queue per partition; one fsync covers many producers; a full queue rejects with a retriable error | `PartitionWriterTest`, `BrokerProduceTest` |
| Crash safety | A child process is killed with `kill -9` during appends; every acknowledged record survives under `EVERY_APPEND` | `CrashRecoveryTest` |
| Wire protocol v1 and server | Length-prefixed binary protocol over TCP with frame, connection and idle limits, and graceful shutdown. No authentication or TLS, loopback by default | `CodecTest`, `CodecFuzzTest`, `ServerTest` |

The property-based test found a real bug: when a read's byte budget ran out in the middle of a segment, the read loop continued into the next segment and could silently skip offsets. It was fixed, and `LogTest.readThatFillsUpInsideASegmentDoesNotSkipToTheNextSegment` now pins the behaviour. See [lesson 01](docs/learning/01-durable-log.md).

Known debt: a jcstress check of the `endOffset` publication.

### Console and control plane (Phase 3)

Read-only inspection of an Apache Kafka cluster, plus a local stack to try it. No authentication yet: the stack binds to loopback only.

| Feature | How | Docs |
|---|---|---|
| Control plane | Spring Boot REST API (OpenAPI first) with PostgreSQL metadata: register and test a cluster behind a host allowlist; list topics, partitions and consumer groups with lag; browse events (paged, filtered, truncated). It never writes to Kafka. | [control-plane](docs/control-plane/README.md), [openapi.yaml](docs/api/openapi.yaml) |
| Redaction | Values of sensitive JSON fields (for example `password`, `cardNumber`) are replaced on the server before they leave the control plane | [control-plane](docs/control-plane/README.md) |
| Live lag | Server-sent events stream group lag and topic rates | [control-plane](docs/control-plane/README.md) |
| Web console | React SPA served by the control plane under a strict CSP: clusters, topics, event explorer, consumer groups, live view | [console](docs/console/README.md) |
| Compose stack and demo producer | Kafka 4.x (KRaft), PostgreSQL, the app and a demo workload with three topics and three consumer groups | [deploy/compose](docs/deploy/compose.md), [demo-producer](demo-producer/README.md) |

## Durability, precisely

What `append` guarantees depends on the flush policy you choose:

| Policy | `append` returns after | Survives process crash | Survives OS crash or power loss |
|---|---|---|---|
| `EVERY_APPEND` (default) | write + `fdatasync` | yes | yes, on Linux, if the drive honours flushes |
| `OS_PAGE_CACHE` | write to the page cache | yes | no: recent acknowledged records can be lost |

Readers never see a record before it is written (and, under `EVERY_APPEND`, fsynced), so a reader cannot observe a half-written record. Durability claims are made for Linux only: on macOS `fsync` does not flush the drive cache, and on Windows the directory entry of a new segment file is not fsynced. Details, the record layout and the recovery rules are in [storage-format.md](docs/engine/storage-format.md).

## Architecture

The engine, control plane, console and demo producer exist in code today; the Compose stack runs the last three. Every other box below is planned.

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

The experimental engine and the Kafka tooling are kept apart on purpose ([ADR-0002](docs/adr/0002-separate-experimental-engine-from-kafka.md)). User traffic never goes through the experimental engine.

| | **StreamCore Engine** | **StreamCore Connect** |
|---|---|---|
| Purpose | Learn and show how a log-based broker works | Real user workloads |
| Data plane | Custom Java log, own protocol | Apache Kafka through the official clients |
| Claims | Experimental; not production-ready, not Kafka-compatible | Inherits Kafka's guarantees |

Full design: [ARCHITECTURE.md](docs/architecture/ARCHITECTURE.md).

## Quick start

### Try the console

Prerequisites: Git and Docker with Compose v2.

```bash
git clone https://github.com/SukhmanAulakh18/streamcore.git
cd streamcore
docker compose up -d --build --wait
```

Then open <http://localhost:8080>. The bundled demo cluster `local-compose` is already registered: you will see its topics (`orders`, `payments`, `customer-events`), events with sensitive fields redacted, consumer groups with lag, and a live view. The first start builds the images and takes a few minutes. It listens on loopback only and has no login yet. Stop and delete the data with:

```bash
docker compose down -v
```

More in [docs/deploy/compose.md](docs/deploy/compose.md).

### Build and run the engine

Prerequisites: JDK 21 and Git (plus Docker running for the control-plane tests). Gradle downloads itself through the wrapper.

```bash
./gradlew build
```

Run the demo. It appends records in batches, closes the log, reopens it (which runs recovery), verifies checksums and reads everything back:

```bash
./gradlew :engine:run --args="/tmp/streamcore-demo 10000"
```

Output has this shape (`<n>` values depend on your run):

```text
dir:          /tmp/streamcore-demo
flush policy: EVERY_APPEND
appended:     10000 records (offsets 0..9999)
read back:    10000 records after reopen, all checksums valid
segments:     <n>, <n> bytes on disk
last record:  offset 9999, value {"event":"page_view","seq":9999}
```

To compare with the weaker flush policy, use a fresh directory:

```bash
./gradlew :engine:run --args="/tmp/streamcore-demo-pc 10000 page-cache"
```

The demo is a smoke test, not a benchmark. Setup notes for macOS and Windows are in [docs/setup.md](docs/setup.md).

### Run the engine server

The server is experimental. It has no authentication and no TLS and binds to loopback (`127.0.0.1`) by default, so do not expose it to an untrusted network. See [docs/engine/server.md](docs/engine/server.md).

```bash
./gradlew :engine:runServer -PserverArgs="--data-dir /tmp/sc --port 7171"
```

Using the log from Java:

```java
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

try (Log log = Log.open(Path.of("/tmp/my-log"), LogConfig.defaults())) {
    long offset = log.append(
        "user-1".getBytes(StandardCharsets.UTF_8),
        "signed_up".getBytes(StandardCharsets.UTF_8));          // throws IOException

    List<Record> records = log.read(offset, 1 << 20);           // up to ~1 MiB; throws IOException
    System.out.println(records.getFirst().offset());
}   // close() flushes and releases the log
```

## Roadmap

A phase is done only when its software works end to end, its tests pass in CI and its docs are updated.

| Phase | Goal | Status |
|---|---|---|
| 0 | Requirements, threat model, decisions | ✅ |
| 1 | Single-node durable log | ✅ |
| 2 | Concurrency, partitions, networking | ✅ |
| 3 | Local console and read-only Kafka inspection | ✅ |
| 4 | Accounts, workspaces, security baseline | ✅ |
| 5 | Reliability lab, replay, dead letter queue | ✅ |
| 6 | Benchmarks, profiling, measured optimisation | ✅ |
| 7 | Experimental replication | 🟡 |
| 8 | Diagnostics (rules first, optional LLM later) | ⬜ |
| 9 | Deploy, observe, harden | ⬜ |
| 10 | Public release and iteration | ⬜ |

The v0.1 public release is Phases 0 to 5 plus rule-based diagnostics. Details and acceptance criteria: [roadmap.md](docs/plan/roadmap.md).

## Project layout

```text
control-plane/               Phase 3: Spring Boot API, Flyway migrations, Kafka inspection (Dockerfile builds it with the console)
console/                     Phase 3: React + Vite web console
demo-producer/               Phase 3: demo workload for the Compose stack
lab/                         Phase 5: reliability lab library and the streamcore-lab CLI
lab-sample/                  Phase 5: sample order processor with seeded bugs (the lab's system under test)
bench/                       Phase 6: JMH microbenchmarks (results in docs/benchmarks/)
loadgen/                     Phase 6: open-loop load generator with HdrHistogram
e2e/                         Playwright gate test (Phases 3 and 4)
scripts/                     gate.sh
docker-compose.yml           local stack: Kafka, PostgreSQL, control plane, demo producer (Toxiproxy in the lab profile)
engine/                      Phases 1 and 2: durable log, broker, wire protocol, server
  src/main/java/.../engine/
    log/                     Log, LogConfig, FlushPolicy, Record, RecordFormat, Segment, exceptions
    broker/                  Broker, partitions, group commit, consumer offsets
    protocol/                wire protocol v1 codec and framing
    server/                  TCP server and ServerMain
    client/                  blocking client
    demo/                    LogDemo, the runnable smoke test
  src/test/java/.../engine/
    log/                     unit, recovery, retention, concurrency and property tests
docs/
  product/                   PRD
  architecture/              architecture, technology selection, data model and API proposal
  security/                  threat model
  engine/                    storage format
  api/                       OpenAPI contract
  control-plane/             control plane guide
  console/                   console guide
  deploy/                    Docker Compose guide
  adr/                       architecture decision records
  plan/                      roadmap
  learning/                  curriculum and lessons
gradle/                      version catalog and wrapper
.github/workflows/           CI
```

Planned modules: Connect, Lab, Benchmarks, Replication, Diagnostics, Observe, CLI/SDK, Deploy.

## Documentation

- **Product:** [PRD](docs/product/PRD.md)
- **Architecture:** [Architecture](docs/architecture/ARCHITECTURE.md), [Technology selection](docs/architecture/technology.md), [Data model and API proposal](docs/architecture/data-model-and-api.md)
- **Security:** [Threat model](docs/security/threat-model.md)
- **Control plane and console:** [Control plane](docs/control-plane/README.md), [OpenAPI contract](docs/api/openapi.yaml), [Console](docs/console/README.md), [Docker Compose](docs/deploy/compose.md), [Demo producer](demo-producer/README.md)
- **Engine:** [Storage format and durability](docs/engine/storage-format.md), [Write path](docs/engine/write-path.md), [Consumer offsets](docs/engine/consumer-offsets.md), [Wire protocol v1](docs/engine/protocol.md), [Server and client](docs/engine/server.md)
- **Decisions:** [ADR index](docs/adr/README.md) (ADRs), including [ADR-0014](docs/adr/0014-control-plane-read-only-kafka-inspection.md) and [ADR-0015](docs/adr/0015-console-as-static-spa.md)
- **Plan:** [Roadmap](docs/plan/roadmap.md), [Audit](docs/AUDIT.md)
- **Learning:** [Curriculum](docs/learning/curriculum.md), [Lesson 01: the durable log](docs/learning/01-durable-log.md)
- **Setup:** [Local setup](docs/setup.md)

## Engineering principles

- **Correctness before performance.** Invariants are tested before anything is optimised.
- **Measure before optimising.** Optimise only what a profile shows.
- **No fabricated metrics.** A number comes from a measurement, or it is labelled as demonstration data.
- **Explicit delivery guarantees.** Durability and acknowledgement semantics are documented and tested, never implied.
- **Bounded resources and backpressure.** Queues, requests, pages and experiments have limits.
- **Self-hosted first.** No vendor lock-in; the hosted edition uses synthetic workloads.
- **Decisions recorded as ADRs.** A decision is written down before it is implemented.
- **Working software at every milestone.** Each phase ends with something that runs and passes CI.

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) and [AGENTS.md](AGENTS.md) before opening a pull request.

## Security

Report vulnerabilities as described in [SECURITY.md](SECURITY.md). The design-level analysis is in the [threat model](docs/security/threat-model.md).

## License

Apache-2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

Apache Kafka, Kafka and the Kafka logo are trademarks of the Apache Software Foundation. StreamCore is an independent project, not affiliated with or endorsed by the ASF.
