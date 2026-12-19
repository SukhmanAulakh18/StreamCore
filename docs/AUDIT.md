# Audit of the StreamCore master prompt

Reviewed 2026-12-19, before any code was written. The proposal is strong: it already insists on measurement, honest claims, bounded resources and correctness gates. These are the changes I made or recommend, most important first. Each one is reflected in the other documents in `docs/`.

## Changes adopted

### 1. Ship a useful product earlier: Kafka inspection before the full SaaS
The original order builds the full dashboard, authentication and workspaces (Phase 3) before touching real Kafka (Phase 4). But users get value from **StreamCore Connect** (seeing their topics, lag and failed events), not from the experimental broker, which is a learning and demonstration artifact.

**Change:** after the single-node engine (Phases 1–2), build a **local, single-user, self-hosted** console with read-only Kafka inspection first (new Phase 3). Accounts, workspaces and tenant isolation come next (Phase 4), and they must exist before anything is hosted publicly. See `plan/roadmap.md`.

### 2. Self-hosted first; the hosted edition runs synthetic workloads only
A hosted service that connects to customer Kafka clusters must hold their credentials and open network connections to addresses users type in. That is the biggest security risk in the whole design (credential custody plus server-side request forgery).

**Change:** v1 is self-hosted (Docker Compose). The public website hosts docs and a **sandbox** running StreamCore's own synthetic events against its own Kafka. Connecting a hosted instance to private clusters waits for an outbound connector agent (ADR-0007).

### 3. One phase numbering
Section 18 numbers phases 0–10, while the tracker numbers them 1–9 with different contents. `plan/roadmap.md` is now the single source and uses 0–10.

### 4. Remove vanity targets
"Automated tests: 100 / 250+" contradicts the proposal's own rule that test counts are not evidence of correctness. **Removed.** Every milestone instead has explicit acceptance criteria and named invariants. "External developer testers" stays: it measures whether the product is useful.

### 5. Every performance target names its durability policy
Section 7 says p99 20 ms → 5 ms and Section 16 says sub-10 ms. More importantly, numbers mean nothing without the flush policy. Forcing data to disk (`fsync`) on every append costs anywhere from microseconds to milliseconds depending on the drive. **Change:** targets are always reported per flush policy and batch size. See `engine/storage-format.md` and ADR-0006. No number is claimed until a published benchmark measures it.

### 6. macOS and Windows durability caveats are documented
Java's `FileChannel.force` maps to `fdatasync`/`fsync`. On Linux that asks the drive to persist data. On **macOS**, `fsync` does not flush the drive's write cache (that needs `F_FULLFSYNC`, which Java does not expose), so power-loss durability is weaker there. On **Windows**, a directory cannot be fsynced, so a newly created segment file's name may not survive a power loss. Durability claims are therefore made for Linux only.

### 7. Consensus: use a library, do not invent one
Replication (Phase 7) should start from published Raft research and an established Java implementation such as **Apache Ratis** for leader election and metadata, instead of a hand-made protocol. Custom consensus stays "research only", as the proposal's scope table already says.

### 8. Payload privacy is a first-class requirement
The event explorer shows customer payloads, which can contain personal data. **Added:** payload preview size limits, per-workspace redaction rules (field masks), no payload storage in PostgreSQL, and AI analysis on aggregated metrics only unless the workspace explicitly enables sample sharing (threat model T-9, T-12).

### 9. Schema validation starts simple
"Schema validation" could mean running a full schema registry. **Change:** v1 validates JSON payloads against JSON Schema documents stored per topic. Reading from an existing Confluent-compatible schema registry (Avro, Protobuf) comes later, and only if users ask for it.

### 10. Pin Kafka 4.x
Apache Kafka 4.0 removed ZooKeeper, so KRaft is the only mode. Pin Kafka 4.x and the matching official client. Exact versions are chosen and checked for CVEs when Phase 3 starts.

### 11. Trademarks
Kafka, Confluent, Redpanda and the other names are trademarks of their owners. StreamCore says "works with Apache Kafka®" and never "Kafka-compatible" for its own engine (the proposal already says this; ADR-0002 makes it binding).

## Kept as proposed
Java 21, a Gradle monorepo with modules created only when needed, Spring Boot, Next.js with TypeScript, PostgreSQL for metadata, OpenAPI-first APIs, Testcontainers, JMH, Docker Compose before cloud, and an optional LLM behind an interface with deterministic rules first. The architecture principles, invariants and definition of done are kept unchanged.

## Scope realism
Phases 0–10 are several years of work for one engineer working part-time. The **first public release (v0.1)** is defined as Phases 0–5 plus a basic version of the deterministic diagnostics (rules only, no LLM). That is already a real, usable product. Everything after it is iterative.
