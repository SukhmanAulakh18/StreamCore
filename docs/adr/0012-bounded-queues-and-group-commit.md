# ADR-0012: Bounded per-partition queues with group commit

## Status
Accepted (2026-12-19). Implemented in Phase 2.

## Context
Phase 1 serialised appends with a lock, so every produce request paid for its own fsync, and nothing limited how many requests could wait for that lock. Under overload, memory and latency grow without bound. The engine's invariants require bounded memory and ordering within a partition.

## Options considered
1. Lock per append (Phase 1 behaviour): one fsync per request, no queue limit.
2. Unbounded queue plus batching: shares fsyncs, but memory grows with the backlog.
3. Bounded, byte-limited queue per partition, one writer thread, reject when full.

## Decision
Option 3. Each partition has a queue limited by encoded bytes (`maxQueuedBytesPerPartition`) and one writer thread. The writer appends up to `maxBatchBytes` of queued requests with a single `Log.append` call (one fsync). A request that does not fit is rejected at once with `BrokerOverloadedException`. After an append failure the partition fails stop (`PartitionUnavailableException`) until restart.

## Reasons
- Memory is bounded under any load: queued plus in-flight bytes never exceed the limit.
- Many concurrent producers share one fsync (group commit).
- One FIFO queue and one writer preserve the order requests were accepted in.
- Rejection is immediate and retriable, so overload is visible to clients instead of turning into latency.
- After a failed fsync the page cache state is unknown (PostgreSQL "fsyncgate", 2018); continuing could acknowledge non-durable data. Restart runs recovery.

## Trade-offs
- The thread hand-off adds latency at low load (to be measured in Phase 6).
- Rejection pushes retry and backoff work to clients.
- Fail-stop needs a restart to recover a partition.
- One platform thread per partition; fine for the current partition limits.

## Validation
`PartitionWriterTest` (deterministic overload, group commit, batch splitting, fail-stop, close, concurrency), `BrokerProduceTest`.

## Revisit when
Phase 6 profiles show the hand-off cost matters, or thread-per-partition does not scale.
