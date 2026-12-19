# ADR-0006: Explicit flush policies; publish records only after the write

## Status
Accepted (2026-12-19). Implemented in Phase 1.

## Context
"Durable" is meaningless without saying which failure it survives. Writing data to the OS page cache survives a process crash but not a power loss; `fsync` survives both, at a large cost per call.

## Decision
- `FlushPolicy.EVERY_APPEND` (the default): fdatasync before acknowledging.
- `FlushPolicy.OS_PAGE_CACHE`: acknowledge after the write; flush on close, on segment roll, or when asked.
- Batch appends share one fsync.
- Readers can see a record only after the append that wrote it has returned (`endOffset` is published last).
- Every benchmark result states the policy it used.

## Trade-offs
`EVERY_APPEND` throughput depends on the drive's fsync latency. Group commit across concurrent producers (Phase 2) recovers most of it.

## Validation
`LogTest.worksWithPageCacheFlushPolicy`, `ConcurrencyTest` (readers never see partial records). Crash-consistency tests with a real kill -9 come in Phase 2.

## Revisit when
Replication (Phase 7) makes acknowledgement depend on replicas instead of the local fsync.
