# ADR-0008: Recovery truncates the active tail and fails loudly elsewhere

## Status
Accepted (2026-12-19). Implemented in Phase 1.

## Context
After a crash, the last write may be torn. Elsewhere in the log, damage means acknowledged data is broken.

## Options considered
1. Always truncate at the first bad record anywhere
2. Always fail
3. Truncate only the active segment's tail; fail for sealed segments and for gaps between segments

## Decision
Option 3. Opening validates the whole active segment, plus the region after the last index entry of each sealed segment. A full `verify()` is available for operators.

## Reasons
Option 1 silently deletes acknowledged data. Option 2 makes every ordinary crash need a human.

## Trade-offs
- Damage inside a sealed segment is found on read, not on open, because full scans on every startup would make startup cost grow with log size.
- Media damage in the middle of the active segment cannot be told apart from a torn write, so it is truncated (documented limitation).

## Validation
`RecoveryTest` (9 scenarios).

## Revisit when
Replication allows repairing from a replica instead of truncating.
