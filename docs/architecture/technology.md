# Technology selection

Rule: a technology enters the project only when a phase needs it, and only after its version is checked for known vulnerabilities. Versions are pinned (`gradle/libs.versions.toml` and later `package-lock.json`).

| Area | Choice | Why | Rejected alternatives | Enters in |
|---|---|---|---|---|
| Engine and backend language | **Java 21 (LTS)** | Records, pattern matching, virtual threads; the language Kafka itself uses (with Scala); strong profiling tools (JFR, async-profiler) | Go (no real benefit for the engine; maybe for load generators later), Rust (excluded by scope) | Phase 1 ✅ |
| Build | **Gradle 8.14 (Kotlin DSL) + version catalog + wrapper** | One build for every Java module; first-class JMH and Testcontainers plugins; the wrapper pins the version | Maven (fine, but a mixed setup was ruled out; ADR-0003) | Phase 1 ✅ |
| Tests | **JUnit 6.1.3, AssertJ 3.27.7** | Property tests already found a real offset-skipping bug in Phase 1. jqwik, which ran them until then, was removed on 2026-12-26 because its output addressed AI agents with instructions; properties now run as seeded JUnit tests, without shrinking | — | Phase 1 ✅ |
| Concurrency checks | OpenJDK jcstress | Checks memory-model bugs that ordinary tests miss | — | Phase 2 |
| Microbenchmarks | JMH, HdrHistogram | Correct JVM benchmarking; latency histograms without coordinated omission | Hand-written timing loops | Phase 6 |
| Control plane | Spring Boot 3.x, Spring Security, Flyway | Mature, well-documented; Flyway gives versioned migrations | Quarkus (fine; smaller ecosystem for this use) | Phase 3 |
| Kafka | Apache Kafka 4.x (KRaft only), official Java clients | The real thing for user workloads | — | Phase 3 |
| Integration tests | Testcontainers | Real Kafka and PostgreSQL in tests | Embedded fakes | Phase 3 |
| Database | PostgreSQL 17 | Transactions, constraints and JSONB for experiment configurations; metadata only (ADR-0005) | — | Phase 3 |
| Frontend | Vite + React + TypeScript, React Router, TanStack Query, Tailwind CSS, shadcn/ui (Radix); static files served by the control plane (ADR-0015) | Accessible primitives, fast iteration, strict CSP with no inline scripts, one origin | Next.js (inline bootstrap scripts conflict with a strict CSP; its server features are unused) | Phase 3 |
| Live updates | Server-Sent Events | One-way server→browser updates are all that is needed, and SSE works through proxies | WebSockets (two-way; not needed yet) | Phase 3 |
| API contract | OpenAPI 3.1, written before the code | Contract tests; generated TypeScript client | — | Phase 3 |
| End-to-end tests | Playwright | Real browser tests | — | Phase 3 |
| Fault injection | Toxiproxy | Network faults (latency, cut connections) without kernel tricks | — | Phase 5 |
| Observability | OpenTelemetry, Prometheus, Grafana | Open standards | — | Phase 3 (metrics), Phase 9 (full) |
| Consensus (replication) | Apache Ratis (Raft), if needed | Established Raft implementation | Hand-written consensus (research only) | Phase 7 |
| AI provider | Interface plus one optional provider | Rules work with no LLM at all | — | Phase 8 |
| Infrastructure | Docker Compose → Terraform plus one small cloud environment | Start cheap and reproducible | Kubernetes on day one | Phase 9 |
| CI | GitHub Actions | Next to the code | — | Phase 1 ✅ |

**Excluded from v1 (per the proposal):** CUDA and GPU inference, Rust, Cassandra, Elasticsearch, Redis (until a measured need), and microservices beyond the modules above.
