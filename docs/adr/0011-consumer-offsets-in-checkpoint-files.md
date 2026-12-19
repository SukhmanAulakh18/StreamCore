# ADR-0011: Store consumer offsets in per-group checkpoint files
## Status
Accepted (2026-12-19). Implemented in Phase 2 (milestone 2.3).
## Context
Consumer groups need committed offsets that survive broker restarts and crashes. A committed offset must never be lost, half-written, or silently reset, because that would cause reprocessing or skipping of data.
## Options considered
1. An internal compacted offsets log (Kafka's `__consumer_offsets` approach). It needs log compaction, which the engine does not have.
2. PostgreSQL. It would put the control plane in the data path (see ADR-0005).
3. Per-group atomic checkpoint files.
## Decision
Keep one checkpoint file per group, `<dataDir>/offsets/<group>.offsets`. Each commit rewrites the whole file by writing a temp file, fsyncing it, atomically renaming it over the old file, and fsyncing the directory. The file ends with a CRC32C trailer.
## Reasons
- Simple: no compaction, no extra log type.
- Crash-safe: a reader always sees either the old file or the new one, never a mixture.
- Corruption is detected (magic, lengths, CRC32C) and fails loudly instead of resetting offsets.
- Groups commit in parallel because each has its own file and lock.
## Trade-offs
- Every commit rewrites the whole group file, O(partitions in the group).
- No history of earlier commits.
## Validation
`ConsumerOffsetsTest` (persistence, atomic multi-entry validation, leftover temp files, corruption, concurrency) and `DeliverySemanticsTest`.
## Revisit when
Commit rate or group size makes the rewrites measurable in a benchmark, or replication needs offsets replicated (Phase 7).
