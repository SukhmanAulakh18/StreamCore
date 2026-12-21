# StreamCore wire protocol v2

This is StreamCore's own binary protocol. It is **not** the Kafka wire protocol and is not compatible with Kafka clients. The engine is experimental.

Code: `io.github.sukhmanaulakh18.streamcore.engine.protocol` (`Codec`, `FrameIO`, `ProtocolReader`, `ProtocolWriter`). Milestone 2.5a ships the codec only; the socket server comes later.

## Framing

All integers are big-endian. Every message is a length-prefixed frame.

```
Request:   int32 size | int16 apiKey | int16 apiVersion | int32 correlationId | body
Response:  int32 size | int32 correlationId | int16 errorCode | body
```

`size` is the number of bytes after the size field. A request frame is at least 8 bytes. If `errorCode != 0` the response body is just `STRING message` (at most 1024 UTF-8 bytes, no stack traces).

## Types

| Type | Encoding |
|------|----------|
| INT8 / INT16 / INT32 / INT64 | Signed big-endian integers of 1, 2, 4, 8 bytes |
| STRING | int16 length (0..32767) + UTF-8 bytes. Never null. Invalid UTF-8 is rejected |
| BYTES | int32 length (>= 0) + bytes |
| NULLABLE_BYTES | int32 length (-1 = null) + bytes. An empty key (length 0) differs from a null key |
| ARRAY&lt;T&gt; | int32 count (>= 0) + items |

## APIs (all `apiVersion` 2)

Version 2 (milestone 7.1, ADR-0022) added leader epochs, acks, per-partition leadership and two replication APIs. **Version 1 frames are rejected with UNSUPPORTED_VERSION** (v1 layouts are frozen but no longer served; the experimental engine has no compatibility promise). Fields new in v2 are appended at the end of the request/response body.

| Key | Name | Request body | Response body |
|-----|------|--------------|---------------|
| 0 | HEALTH | (empty) | `INT8 status` (1 = serving) |
| 1 | METADATA | `ARRAY<STRING> topics` (empty = all) | `ARRAY<{STRING topic, INT16 errorCode, INT32 partitionCount, ARRAY<{INT32 partition, INT32 leaderId, INT32 leaderEpoch}> partitions}>` (single-node: leaderId 0, leaderEpoch 0; leaderId -1 = no leader) |
| 2 | CREATE_TOPIC | `STRING topic, INT32 partitions` | (empty) |
| 3 | PRODUCE | `STRING topic, INT32 partition, ARRAY<{INT64 timestamp, NULLABLE_BYTES key, BYTES value}> records, INT32 leaderEpoch, INT16 acks` | `INT32 partition, INT64 baseOffset` |
| 4 | FETCH | `STRING topic, INT32 partition, INT64 offset, INT32 maxBytes, INT32 leaderEpoch` | `INT64 startOffset, INT64 endOffset, ARRAY<{INT64 offset, INT64 timestamp, NULLABLE_BYTES key, BYTES value}>` |
| 5 | COMMIT_OFFSET | `STRING group, STRING topic, INT32 partition, INT64 offset` | (empty) |
| 6 | FETCH_OFFSET | `STRING group, STRING topic, INT32 partition` | `INT64 committedOffset (-1 = none), INT64 lag` |
| 7 | REPLICA_FETCH | `INT32 replicaId, STRING topic, INT32 partition, INT64 fetchOffset, INT32 lastFetchedEpoch, INT32 leaderEpoch, INT32 maxBytes` | `INT64 highWatermark, INT64 logStartOffset, ARRAY<{INT32 epoch, INT64 firstOffset}> boundaries, ARRAY<{INT64 offset, INT64 timestamp, NULLABLE_BYTES key, BYTES value}> records` |
| 8 | OFFSET_FOR_LEADER_EPOCH | `STRING topic, INT32 partition, INT32 leaderEpoch, INT32 requestedEpoch` | `INT32 epoch, INT64 endOffset` (-1, -1 = UNDEFINED) |

### Leader epochs and acks (v2)

- `leaderEpoch` in PRODUCE, FETCH, REPLICA_FETCH and OFFSET_FOR_LEADER_EPOCH is the epoch the client believes is current; **-1 = unknown**, below -1 is malformed. A broker answers FENCED_LEADER_EPOCH if the epoch is older or newer than its own for that partition, and NOT_LEADER if it does not lead the partition.
- `acks` in PRODUCE: **1 = LEADER** (acknowledged per the leader's flush policy), **-1 = ALL** (acknowledged once every in-sync replica has the records; NOT_ENOUGH_REPLICAS if too few are in sync). Any other value is malformed.
- REPLICA_FETCH: `lastFetchedEpoch` is the epoch of the follower's last record (-1 for an empty log). `boundaries` lists the epochs that start inside `records` as (epoch, firstOffset), ascending, so a follower can rebuild its leader-epoch cache without per-record epochs. OFFSET_FOR_LEADER_EPOCH answers with KIP-101 semantics: the largest leader epoch `<= requestedEpoch` and the offset where it ended (see storage-format.md).
- **Cluster mode (milestone 7.3):** `acks=-1` completes when the leader's high watermark passes the records (NOT_ENOUGH_REPLICAS if the ISR is below min.insync, before the append or if it shrank before the HW passed); FETCH returns only records below the high watermark and its `endOffset` is the high watermark; REPLICA_FETCH answers OFFSET_OUT_OF_RANGE when the fetch offset or the follower's last epoch does not match the leader's log. See replication.md.
- **Single-node broker:** its epoch is always 0 and it ignores `acks`. A PRODUCE or FETCH with `leaderEpoch > 0` is answered with FENCED_LEADER_EPOCH; 0 and -1 are accepted. REPLICA_FETCH and OFFSET_FOR_LEADER_EPOCH are answered with INVALID_REQUEST ("replication is not enabled").

Structural rules checked by the codec (violations are `MalformedFrameException`):

- PRODUCE needs at least one record. `partition = -1` means the broker chooses and then exactly one record is allowed. Any other negative partition is invalid.
- PRODUCE `acks` must be 1 or -1; epochs must be >= -1; REPLICA_FETCH needs `replicaId >= 0`, `fetchOffset >= 0`, `maxBytes >= 1`; OFFSET_FOR_LEADER_EPOCH needs `requestedEpoch >= 0`.
- FETCH `maxBytes` must be at least 1; partitions in FETCH, COMMIT_OFFSET and FETCH_OFFSET must be >= 0.

Topic names, partition ranges, offset ranges and sizes are checked by the broker, not the codec.

## Error codes

| Code | Name | Retriable |
|------|------|-----------|
| 0 | NONE | no |
| 1 | UNKNOWN_SERVER_ERROR | no |
| 2 | INVALID_REQUEST | no |
| 3 | UNSUPPORTED_VERSION | no |
| 4 | UNKNOWN_API | no |
| 5 | UNKNOWN_TOPIC | no |
| 6 | INVALID_PARTITION | no |
| 7 | TOPIC_EXISTS | no |
| 8 | INVALID_NAME | no |
| 9 | OFFSET_OUT_OF_RANGE | no |
| 10 | RECORD_TOO_LARGE | no |
| 11 | OVERLOADED | yes |
| 12 | PARTITION_UNAVAILABLE | no |
| 13 | CORRUPT_RECORD | no |
| 14 | INVALID_OFFSET | no |
| 15 | SHUTTING_DOWN | yes |
| 16 | FRAME_TOO_LARGE | no |
| 17 | NOT_LEADER | no |
| 18 | FENCED_LEADER_EPOCH | no |
| 19 | NOT_ENOUGH_REPLICAS | yes |
| 20 | LEADER_NOT_AVAILABLE | yes |

A client that receives an unknown code should treat it as UNKNOWN_SERVER_ERROR (`ErrorCode.fromCode` does).

## Safety rules

- **Max frame size.** `FrameIO.readFrame` rejects a frame whose size exceeds the configured maximum (`FrameTooLargeException`) or is below the minimum (`MalformedFrameException`) before reading or allocating the body.
- **Validated lengths.** Every string length, bytes length and array count is checked against the bytes actually left in the frame before any allocation. An array count must also fit `count * minimum item size` in the remaining bytes, so a 4-byte frame cannot make the reader allocate gigabytes.
- **No leftovers.** Unread bytes after a body are a protocol violation.
- **No internals in errors.** Error messages are short, truncated at a UTF-8 character boundary, and never contain stack traces.
- **Unknown api or version.** The server answers with an error response (UNKNOWN_API or UNSUPPORTED_VERSION) carrying the request's correlation id, rather than dropping the connection. `UnknownApiException`, `UnsupportedVersionException` and `MalformedFrameException` (when the header was readable) carry the correlation id for this purpose.
- **Fuzzed.** `CodecFuzzTest` feeds random and mutated frames to `Codec.decodeRequest`, which may only fail with the three protocol exceptions above.

## Versioning policy

New behaviour ships as a new `apiVersion` number for the affected api, or a new api key. Version 2 layouts are frozen once released (v1 was replaced by v2 before any external user existed); a v1 request is never reinterpreted. Servers reject versions they do not implement with UNSUPPORTED_VERSION.
