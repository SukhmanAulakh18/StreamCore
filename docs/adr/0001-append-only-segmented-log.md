# ADR-0001: Use an append-only segmented log

## Status
Accepted (2026-12-19). Implemented in Phase 1.

## Context
The engine needs durable, ordered event storage with efficient sequential writes and offset-based reads.

## Options considered
1. Relational database storage
2. A single unbounded binary file
3. Append-only segmented binary logs

## Decision
Use append-only segmented binary logs, each segment with a sparse offset index.

## Reasons
- Sequential writes are the fastest pattern on both disks and SSDs, and they suit the OS page cache.
- Retention deletes whole files instead of rewriting data.
- Offset lookup is a binary search over a small index plus a short scan.
- Clear recovery boundaries: only the active segment can have a torn tail.

## Trade-offs
- Needs custom recovery logic and file-format versioning.
- Managing segments adds complexity.

## Validation
`RecoveryTest`, `LogTest` (segment rolls, reads at every offset), `LogPropertyTest`, `ConcurrencyTest`.

## Revisit when
Profiling or correctness tests show a limitation, for example when compaction or a time index is needed.
