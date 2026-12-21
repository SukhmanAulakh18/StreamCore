# Engine storage format and durability (v1)

Status: implemented in `engine/src/main/java/.../engine/log/`, covered by `engine/src/test/...`.

## Files
One partition's log is a directory of **segments**. Each segment is a pair of files named by its first (base) offset, zero-padded to 20 digits so that sorting by name sorts by offset:

```
00000000000000000000.log     records with offsets 0 .. 9999
00000000000000000000.index   sparse index for that file
00000000000000010000.log     records from offset 10000 (the active segment)
00000000000000010000.index
```

Only the newest segment (the **active** one) is ever written to. Every other segment is **sealed**: immutable, and always fully flushed to disk before the next segment is created, whatever the flush policy.

## Record format (`magic = 1`)
All integers are big-endian.

| Field | Type | Notes |
|---|---|---|
| length | int32 | bytes after this field |
| crc | int32 | CRC32C of every byte after this field |
| magic | int8 | format version, `1` |
| attributes | int8 | reserved, must be `0` |
| offset | int64 | absolute offset in the partition |
| timestamp | int64 | epoch milliseconds, set by the producer |
| keyLength | int32 | `-1` means a null key (different from an empty key) |
| valueLength | int32 | |
| key | bytes | |
| value | bytes | |

The fixed overhead is 34 bytes per record. The offset is stored in each record, so recovery can check that offsets increase by exactly one and never needs the index to be correct.

**Why CRC32C:** it is hardware-accelerated on modern x86 and ARM CPUs (Java's `java.util.zip.CRC32C` uses those instructions), and it detects every single-bit error and every burst error up to 32 bits. It catches accidental damage, not tampering; tampering is out of scope for a local log.

**Versioning rule:** a reader that sees an unknown `magic` refuses the record (`CorruptRecordException`) instead of guessing. A future v2 gets a new magic value, and readers learn to handle both.

## Sparse index
`.index` holds 8-byte entries: `int32 relativeOffset` (offset minus base offset) and `int32 filePosition`. An entry is added before a record once at least `indexIntervalBytes` (default 4 KiB) of records have been written since the previous entry. To read offset *N*: binary-search the largest entry ≤ *N*, seek there, and scan forward at most about `indexIntervalBytes`. The index is derived data: it can always be rebuilt from the `.log`.

## Visibility: when a reader can see a record
The log keeps `endOffset` in a `volatile` field and updates it **only after** the bytes are written (and, under `EVERY_APPEND`, fsynced). Readers never go past `endOffset`. So a reader can never see a half-written record, and under `EVERY_APPEND` it never sees a record that could still disappear in a power loss.

## Flush policies and what an acknowledgement means

| Policy | `append` returns after | Survives process crash | Survives OS crash or power loss |
|---|---|---|---|
| `EVERY_APPEND` (default) | write + `fdatasync` | yes | yes, on Linux, if the drive honours flushes |
| `OS_PAGE_CACHE` | write to the page cache | yes | **no**: recent acknowledged records can be lost |

A batch append (`append(List<Entry>)`) writes all of its records with one write and at most one fsync per segment it touches. That is the main way to get throughput under `EVERY_APPEND`.

Platform caveats: on macOS `fsync` does not flush the drive cache, and on Windows the directory entry of a new segment file is not fsynced. Durability claims are made for Linux.

## Recovery on open

| Situation | Action | Why |
|---|---|---|
| Active segment ends with an incomplete or invalid record (nothing valid after it) | **truncate** from the first bad record | A crash can tear the last write. Under `EVERY_APPEND` no acknowledged record is in the torn part. |
| Invalid record in the middle of the active segment | **fail** with `CorruptLogException`, file untouched | A crash tears only the end of an append-only file. If the bad record's length prefix is sane and the very next position holds a record with a good CRC32C and the next expected offset, valid data follows the damage, so it is media damage, not a torn tail, and truncating would drop acknowledged records. **Limit of the check:** a damaged length prefix cannot be skipped, so that case, and damage that is followed by nothing valid, is still treated as a torn tail and truncated. |
| Sealed segment: last index entry is missing, unaligned or stale | rebuild the index by scanning the segment | The index is derived data. |
| Sealed segment: invalid record after its last index entry | **fail** with `CorruptLogException` | Acknowledged data is damaged, and an operator must decide. |
| Sealed segment: invalid record earlier in the file | detected on read (`CorruptRecordException`) or by `Log.verify()` | Opening does not re-read whole sealed segments, which would make startup cost grow with log size. |
| Missing segment (offsets do not continue between files) | **fail** with `CorruptLogException` | Never silently skip offsets. |

## Truncation (`Log.truncateTo(offset)`)
Removes every record at offset `>= offset` (used by a replication follower to discard a divergent tail). No-op when `offset >= endOffset`; `IllegalArgumentException` below `startOffset`.

Order of work, under the append lock and the segments write lock: (1) delete later segments newest first (index file, then log file); (2) truncate the containing segment's `.log` to the record boundary and fsync it; (3) truncate its `.index` to entries below the cut and fsync it; (4) fsync the directory; (5) publish the new `endOffset`. Readers re-check the end offset after taking the read lock, so they see either the old log or the new one, never a half-cut file.

**Crash safety.** Whatever step the process dies at, the files form a contiguous log whose end is `>= offset` and `<=` the old end: later segments disappear newest first (no gap, the tail that remains is intact and merely longer than the target); the cut itself is one file truncate to a record boundary; a stale index after that is rebuilt by the normal recovery of the newest segment; an `.index` with no `.log` (half-deleted segment) is deleted on open. The caller (the replica) simply repeats the truncate after a restart. Truncating below records already acknowledged as committed (the high watermark) is the caller's responsibility; the log does not check it.

## Leader epoch checkpoint (`leader-epoch-checkpoint`)
One per partition directory, written by `engine.replication.LeaderEpochCache` (kept outside `log/` because epochs are a replication concept). Entries are `(epoch, startOffset)`, strictly increasing in epoch and non-decreasing in start offset. `assign` ignores an epoch `<=` the latest and rejects a start offset below the latest start. `endOffsetFor(epoch, logEnd)` returns the largest stored epoch `<= epoch` and the next entry's start (or `logEnd` for the latest), `UNDEFINED (-1, -1)` if `epoch` is below the first entry. Example: entries `[0@0, 1@10, 3@20]`, log end 30, a follower asking for epoch 2 gets `(1, 20)`. `truncateFromEnd(o)` drops entries starting at or after `o` (pair it with `Log.truncateTo(o)`); `truncateFromStart(o)` drops entries wholly below the log start and clamps the first start (retention).

## High watermark checkpoint (`replication-offset-checkpoint`)
One per broker directory, written by `engine.replication.HighWatermarkCheckpoint`: `(topic, partition) -> high watermark`, read on start.

## Checkpoint file container
Both checkpoint files share one container (big endian): `int32 magic, int32 version (1), int32 payloadLength, payload, int32 CRC32C` of everything before it. Magic is `SCEC` for the epoch file and `SCHW` for the high watermark file. Payloads: epoch file `int32 count, count x (int32 epoch, int64 startOffset)`; high watermark file `int32 count, count x (int16 topicLength, UTF-8 topic, int32 partition, int64 highWatermark)`. Writes go to `<name>.tmp`, are fsynced, atomically renamed over the file, then the directory is fsynced. A missing file means "empty"; a file with a bad magic, version, length, CRC or non-monotonic content raises `CorruptCheckpointException`: it is **never silently reset**, because losing an epoch history can cause divergent logs to be accepted.

## Record size limits
`maxRecordBytes` limits **new appends** only (`RecordTooLargeException`). Recovery and reads accept any record whose length prefix fits in the file and is at most the hard bound `RecordFormat.MAX_RECORD_SIZE` (64 MiB, which only guards against allocating from a corrupt length), so lowering `maxRecordBytes` and restarting never truncates or hides acknowledged records. `LogConfig` rejects a `maxRecordBytes` above the hard bound.

## Retention
Retention is off by default (`retentionBytes = -1`, `retentionTime = null`). When either is set, the log applies it each time it seals a segment (a roll during `append`); a failure there is logged and retried at the next roll, never failing the append. Because it runs on rolls, time-based retention does not fire on a partition that has stopped receiving writes. The server exposes `--retention-bytes` and `--retention-ms` (see server.md). `enforceRetention(now)` deletes the oldest **sealed** segments while the log exceeds `retentionBytes`, or while the oldest segment's file was last modified longer ago than `retentionTime`. The active segment is never deleted. After deletion, reads below the new `startOffset` throw `OffsetOutOfRangeException`.
*Shortcut:* age uses the file modification time, not the newest record's timestamp; a per-segment time index replaces it when retention by event time is needed.

## Concurrency model (Phase 1)
- One `ReentrantLock` serialises appends: simple, and easy to reason about.
- Reads take a read lock on the segment list. They run in parallel with each other and with appends, and are blocked only briefly by a segment roll or a retention deletion, so a file is never closed under a reader.
- Positional `FileChannel` reads and writes are thread-safe and do not share a file pointer.
- Lock-free designs are deliberately postponed until profiling shows contention on these locks (proposal principle 2).

## Fail-stop on a failed truncate
If `truncateTo` fails part-way (an `IOException`, or a crash hook in tests), memory and disk may disagree. The log is marked failed: further appends, reads and flushes throw `IllegalStateException` until it is closed and reopened, which recovers from the files. Per partition, the broker's writer likewise stops after any `Throwable` from an append (see write-path.md).

## Known limitations (v1)
- The broker caps partitions summed over all topics (`maxTotalPartitions`, default 4096); `createTopic` beyond it fails with `INVALID_PARTITION`.
- Segments are limited to 2 GiB (positions are `int32`).
- Reads fetch a chunk (up to 64 KiB, or a whole record if it is larger) per positional read and parse records from it, instead of two reads per record (see docs/benchmarks/results/2026-12-20-read-path-optimisation.md).
- An interrupted thread closes a `FileChannel` (`ClosedByInterruptException`). Callers must not interrupt threads that are inside `append` or `read`; Phase 2 adds a worker model that respects this.
- No compaction, no time index, no compression.

## Topics and partitions

A topic is a set of independent partition logs. Layout under the data directory:

```
<dataDir>/topics/<topic>/topic.properties   format.version=1, partitions=N
<dataDir>/topics/<topic>/p-<n>/             one log directory per partition (n = 0..N-1)
```

- `topic.properties` is the creation commit point. Creation makes the partition logs first, then writes `topic.properties.tmp`, fsyncs it, renames it atomically and fsyncs the directory. A topic exists only once `topic.properties` is in place.
- A topic directory without `topic.properties` is an incomplete creation (a crash mid-create). Open ignores it. Creating a topic with that name later deletes the leftovers first, since no producer could have seen it.
- An unknown `format.version`, an invalid `partitions` value or a missing partition directory fails open with `CorruptLogException`.
- Topic and group names match `[A-Za-z0-9._-]{1,200}`, may not be `.` or `..`, and may not start with `__` (reserved). They become directory names, so this also blocks path traversal.
- Ordering holds within a partition only. There is no global order across partitions, because each partition is an independent log with its own offsets.
- Keyed records go to partition `CRC32C(key) mod N` (ADR-0010), so the partition count is fixed at creation in v1.
