# Consumer offsets

A consumer group's committed offset for a partition is **the next offset the group will read** (Kafka's convention). After processing the record at offset N, commit N + 1. Committing exactly the partition's end offset means the group is caught up. A commit beyond the end offset, or a negative one, is rejected: you cannot commit a position that has not been written.

`Broker.commitOffsets(group, Map<TopicPartition, Long>)` validates every entry before storing any, so a rejected call changes nothing. Entries merge into the group's earlier commits. Groups are independent of each other.

## File format

One file per group: `<dataDir>/offsets/<group>.offsets`. All integers are big-endian. Entries are sorted by topic, then partition, so the same state always produces the same bytes.

| Field | Type | Notes |
|---|---|---|
| magic | int32 | `0x53434F31` ("SCO1") |
| entryCount | int32 | |
| entries | repeated | `int16 topicLength`, topic UTF-8 bytes, `int32 partition`, `int64 offset` |
| crc32c | int32 | over every preceding byte of the file |

A file with a wrong magic, length or CRC makes `Broker.open` throw `CorruptLogException` naming the file. Offsets are never silently reset: that would cause silent reprocessing or skipping.

## Atomic replace

Each commit rewrites the group's whole file:

1. Write `<group>.offsets.tmp`. The real file is untouched, so a crash here leaves the old commit intact. Leftover `*.offsets.tmp` files are deleted on open.
2. `force(true)` the temp file. Without it the rename could reach disk before the data, and after a power loss the new name could point at empty or partial content.
3. Atomically rename the temp file over `<group>.offsets`. A reader sees the old file or the new one, never a mixture.
4. fsync the directory. Without it the rename itself may not be durable, and after a power loss the old file could reappear even though the commit call returned.

In memory, the new map is built first, written, and only then swapped in, so a failed write leaves the previous state. Each group has its own lock: commits to one group are serialised, different groups commit in parallel.

The whole-file rewrite costs O(partitions in the group) per commit; see ADR-0011.

## Lag

`lag(group, tp) = endOffset(tp) - committed`, where no commit counts as `startOffset(tp)`. If retention has deleted records past the committed offset, lag still counts from the committed offset, and the consumer's next fetch gets `OffsetOutOfRangeException`.

## Delivery guarantees

The order of "process" and "commit" decides what a crash costs. `DeliverySemanticsTest` demonstrates both with a crash on the fifth of ten records.

- **At-most-once: commit, then process.** A crash between the two loses the record. After restart the consumer resumes past it, so it is never processed (9 of 10 values).
- **At-least-once: process, then commit.** A crash between the two repeats the record. After restart the consumer resumes from the old offset, so it is processed twice (11 effects, one duplicate).

**Exactly-once effects in external systems are not provided.** That would need idempotent processing (so a repeat is harmless) or a transaction covering both the output and the offset commit. The engine offers neither.
