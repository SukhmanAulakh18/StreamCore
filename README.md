# StreamCore

![CI](https://github.com/SukhmanAulakh18/streamcore/actions/workflows/ci.yml/badge.svg)

StreamCore is an open-source platform for understanding, testing and debugging event-streaming systems: an experimental Java broker plus tooling for Apache Kafka®.

## Status

Phase 0 (requirements, threat model, decisions) and Phase 1 (single-node durable log) are done. What exists today is the `engine/` module:

- a durable, segmented, append-only log with offsets
- CRC32C-checked binary records (format v1)
- sparse offset index with binary search
- segment rotation by size
- crash recovery (torn or corrupt tails are truncated; damage elsewhere fails loudly)
- retention by size and age
- explicit flush policies
- tests, including property-based (model-based) and concurrency tests

The engine is **experimental**. It is not production-ready and not Kafka-compatible. See [docs/plan/roadmap.md](docs/plan/roadmap.md) for what comes next.

## Modules

| Module | Status |
|---|---|
| Engine (single-node log) | exists (Phase 1) |
| Connect (read-only Kafka inspection) | planned (Phase 3) |
| Console (web UI, control plane) | planned (Phase 3); accounts in Phase 4 |
| Lab (reliability experiments, replay, DLQ) | planned (Phase 5) |
| Benchmarks and profiling | planned (Phase 6) |
| Replication (experimental) | planned (Phase 7) |
| AI diagnostics | planned (Phase 8) |
| Observe (metrics, tracing, dashboards) | planned (Phase 9) |
| CLI / SDK | planned (Phase 9) |
| Deploy | planned (Phase 9) |

## Quick start

Prerequisites: JDK 21 and Git.

```bash
git clone https://github.com/SukhmanAulakh18/streamcore.git
cd streamcore
```

```bash
./gradlew build
```

```bash
./gradlew :engine:run --args="/tmp/streamcore-demo 10000"
```

The demo appends records, reopens the log, verifies checksums and reads everything back. Its output has this shape:

```text
dir:          <absolute path>
flush policy: <policy>
appended:     <n> records (offsets <first>..<last>)
read back:    <n> records after reopen, all checksums valid
segments:     <n>, <bytes> bytes on disk
last record:  offset <n>, value <text>
```

For macOS and Windows, see [docs/setup.md](docs/setup.md).

## Documentation

- [Product requirements (PRD)](docs/product/PRD.md)
- [Architecture](docs/architecture/ARCHITECTURE.md)
- [Technology selection](docs/architecture/technology.md)
- [Data model and API proposal](docs/architecture/data-model-and-api.md)
- [Threat model](docs/security/threat-model.md)
- [Storage format](docs/engine/storage-format.md)
- [Architecture decision records](docs/adr/README.md)
- [Roadmap](docs/plan/roadmap.md)
- [Curriculum](docs/learning/curriculum.md)
- [Lesson 01: the durable log](docs/learning/01-durable-log.md)
- [Local setup](docs/setup.md)
- [Audit](docs/AUDIT.md)

## Principles

- Correctness before performance.
- Measure before optimizing.
- No fabricated metrics.
- Explicit delivery guarantees.
- Bounded resources.

## License

Apache-2.0, see [LICENSE](LICENSE). Apache Kafka is a trademark of the Apache Software Foundation; StreamCore is not affiliated with it.
