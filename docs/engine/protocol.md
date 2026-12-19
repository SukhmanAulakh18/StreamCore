# StreamCore wire protocol v1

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

## APIs (all `apiVersion` 1)

| Key | Name | Request body | Response body |
|-----|------|--------------|---------------|
| 0 | HEALTH | (empty) | `INT8 status` (1 = serving) |
| 1 | METADATA | `ARRAY<STRING> topics` (empty = all) | `ARRAY<{STRING topic, INT16 errorCode, INT32 partitionCount}>` |
| 2 | CREATE_TOPIC | `STRING topic, INT32 partitions` | (empty) |
| 3 | PRODUCE | `STRING topic, INT32 partition, ARRAY<{INT64 timestamp, NULLABLE_BYTES key, BYTES value}> records` | `INT32 partition, INT64 baseOffset` |
| 4 | FETCH | `STRING topic, INT32 partition, INT64 offset, INT32 maxBytes` | `INT64 startOffset, INT64 endOffset, ARRAY<{INT64 offset, INT64 timestamp, NULLABLE_BYTES key, BYTES value}>` |
| 5 | COMMIT_OFFSET | `STRING group, STRING topic, INT32 partition, INT64 offset` | (empty) |
| 6 | FETCH_OFFSET | `STRING group, STRING topic, INT32 partition` | `INT64 committedOffset (-1 = none), INT64 lag` |

Structural rules checked by the codec (violations are `MalformedFrameException`):

- PRODUCE needs at least one record. `partition = -1` means the broker chooses and then exactly one record is allowed. Any other negative partition is invalid.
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

A client that receives an unknown code should treat it as UNKNOWN_SERVER_ERROR (`ErrorCode.fromCode` does).

## Safety rules

- **Max frame size.** `FrameIO.readFrame` rejects a frame whose size exceeds the configured maximum (`FrameTooLargeException`) or is below the minimum (`MalformedFrameException`) before reading or allocating the body.
- **Validated lengths.** Every string length, bytes length and array count is checked against the bytes actually left in the frame before any allocation. An array count must also fit `count * minimum item size` in the remaining bytes, so a 4-byte frame cannot make the reader allocate gigabytes.
- **No leftovers.** Unread bytes after a body are a protocol violation.
- **No internals in errors.** Error messages are short, truncated at a UTF-8 character boundary, and never contain stack traces.
- **Unknown api or version.** The server answers with an error response (UNKNOWN_API or UNSUPPORTED_VERSION) carrying the request's correlation id, rather than dropping the connection. `UnknownApiException`, `UnsupportedVersionException` and `MalformedFrameException` (when the header was readable) carry the correlation id for this purpose.
- **Fuzzed.** `CodecFuzzTest` feeds random and mutated frames to `Codec.decodeRequest`, which may only fail with the three protocol exceptions above.

## Versioning policy

New behaviour ships as a new `apiVersion` number for the affected api, or a new api key. Version 1 layouts are frozen once released; a v1 request is never reinterpreted. Servers reject versions they do not implement with UNSUPPORTED_VERSION.
