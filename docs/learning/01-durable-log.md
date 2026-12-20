# Lesson 1: The durable append-only log

Code: `engine/src/main/java/io/github/sukhmanaulakh18/streamcore/engine/log/`. Read it next to this lesson. `Log.java` is the entry point.

## 1. Plain explanation
A log is a file you only ever add to at the end. Each entry gets a number, its **offset**: 0, 1, 2, and so on. Readers say "give me everything from offset 40" and remember where they stopped. Nothing is changed in place; old entries are only removed in big chunks when they get too old.

## 2. The computer science
- **Sequential I/O.** Appending at the end of a file means the OS and the drive see one long, predictable stream of writes. The OS batches them in the **page cache** (RAM) and writes them to disk later. Random writes defeat that batching.
- **The page cache is not the disk.** `write()` returns once the bytes are in RAM. They reach the device when the OS decides, or when you call `fsync`/`fdatasync` (`FileChannel.force` in Java). A process crash keeps page-cache data; a power loss does not.
- **Torn writes.** A crash in the middle of a write can leave half a record. That is why every record carries its length and a **checksum** (CRC32C): on restart, we can tell where the valid data ends.
- **Indexing.** Finding offset *N* by scanning from the start is O(n). A **sparse index** (one entry every 4 KiB) plus binary search is O(log n) to find the nearest entry, then a short scan.
- **Memory visibility.** Two threads do not automatically see each other's writes. A `volatile` write followed by a `volatile` read creates a *happens-before* relationship, so a reader that sees the new `endOffset` also sees the bytes written before it.

## 3. Analogy
A ship's logbook. You write entries in ink on the next empty line and number the lines. To find entry 4,000 you use the table of contents at the front, which lists every 50th entry and its page, instead of reading from page one. When the book is full you start a new volume (**segment**), and very old volumes go to the archive shredder (**retention**). If the ship rocks while you are writing the last line, you strike out that smudged line when you sit down again (**recovery**).

## 4. Why StreamCore needs it
Every streaming system (Kafka, Redpanda, Pulsar's BookKeeper, NATS JetStream) is built on this idea. Building one ourselves is how we really understand consumer offsets, replay, retention and why "acknowledged" has to be defined precisely. Those are exactly the things StreamCore's Console and Lab explain to users.

## 5. Alternatives
| Option | Why not (here) |
|---|---|
| Store events in PostgreSQL | B-tree writes, WAL plus table writes, and row overhead; deleting old data means vacuum work |
| One huge file | Retention would have to rewrite the file; recovery would scan everything |
| Memory-mapped files (`MappedByteBuffer`) | Can be faster for reads, but harder to control (page faults, unmapping, error handling on I/O failure). A Phase 6 experiment, measured against `FileChannel` |
| An LSM tree (RocksDB) | Built for key lookups and updates; a log only needs append and scan |

## 6. Trade-offs we chose
- **Correct before fast:** one append lock, and at first two positional reads and a fresh buffer per record. That was simple to reason about, it was measured (Phase 6), and the read path now reads in chunks; see the 2026-12-20 read-path result.
- **Durable by default:** `EVERY_APPEND` fsyncs every append; batching amortises the cost.
- **Fail loudly on acknowledged-data damage, quietly repair torn tails** (ADR-0008).

## 7. Implementation tour
1. `RecordFormat.write/read`: the 34-byte header layout, and the CRC computed over everything after the CRC field.
2. `Segment.append`: computes index entries on record boundaries, does a positional write, then `force(false)` if the policy says so, and only then updates `size` and `nextOffset`.
3. `Log.append`: validates the whole batch, fills the active segment, rolls when the next record does not fit, and publishes `endOffset` last.
4. `Log.read`: bounds check → floor segment by binary search → segment index lookup → `Segment.read` fills a read-ahead chunk (about `maxBytes` plus one index interval, capped at 64 KiB, local to the call because readers run concurrently) with one positional read and parses whole records out of it, refilling for the remainder and growing only for a record bigger than the chunk → stop at `maxBytes`, but always return at least one record. Every record is still CRC32C-checked; keys and values are copied out because records escape to the caller.
5. `Log.open` → `Segment.openActive` (full scan + truncate) / `openSealed` (spot-check the index, scan only the tail) → a gap check between segments.

## 8. Tests and failure cases
`RecoveryTest` damages real files: truncating mid-record, half a length prefix, garbage, a flipped bit, a deleted segment and a corrupt index. `LogPropertyTest` throws random operation sequences at the log and compares the results with an in-memory `List`.

**It found a real bug:** when a read's byte budget ran out in the middle of one segment, the loop went on into the next segment and could add a small record from there, so a consumer would silently skip offsets. The fix: stop as soon as a segment was not read to its end. `LogTest.readThatFillsUpInsideASegmentDoesNotSkipToTheNextSegment` pins it, and it fails if the fix is reverted.

`CrashRecoveryTest` is the real thing: a child JVM (`CrashWriter`) appends and prints each offset only after `append` returns; the test kills it with SIGKILL, reopens the log and checks that every printed offset is present with the right value, over several rounds on the same directory. It proves survival of a process crash (including near segment rolls), not power loss: the OS page cache survives a killed process, so no test here can prove fsync behaviour. Run only it with `./gradlew :engine:test --tests '*CrashRecoveryTest*'`.

**Lesson:** example-based tests are written by someone who already believes the code works. Property-based tests are not.

## 9. Profiling and debugging
- See the files: `ls -l` on the log directory; `xxd 00000000000000000000.log | head` shows the length, CRC, magic byte and offset of the first record.
- Watch the syscalls: `strace -f -e trace=pwrite64,fdatasync,pread64 ./gradlew :engine:run` shows one `fdatasync` per batch.
- Compare the flush policies: run the demo with `page-cache` and without it. (This is a smoke test. Real numbers come from JMH in Phase 6, with the environment published.)
- JFR: `-XX:StartFlightRecording=duration=30s,filename=log.jfr`, then open the recording in JDK Mission Control and look at file I/O events and allocation.

## 10. Interview questions
1. **Why are sequential writes faster than random writes, even on SSDs?** The OS can merge them into large I/Os in the page cache. SSDs write in pages and erase in blocks, and sequential patterns reduce write amplification and work for the drive's garbage collector.
2. **What does `fsync` guarantee, and what doesn't it?** On Linux, that data (and, for `fsync`, metadata) has been handed to the device with a flush request. It does not help if the drive lies about flushing. On macOS it does not flush the drive cache (`F_FULLFSYNC` is needed). And a newly created file also needs its *directory* fsynced.
3. **How do you recover from a torn write?** Length prefix plus checksum: scan from a known-good point, and truncate at the first record that is incomplete or fails its checksum.
4. **Why a sparse index instead of one entry per record?** It is about 1/100 the size, stays in memory, and costs only a short scan per lookup.
5. **How can a reader avoid seeing half-written data without locking?** Publish a high-water mark (`volatile endOffset`) after the write completes, and never read past it.
6. **Why can't Kafka guarantee ordering across partitions?** Each partition is an independent log with its own offsets. There is no single sequence across them unless you pay for global coordination.
7. **What is the difference between at-least-once and exactly-once?** If a consumer commits its offset after processing, a crash causes reprocessing (at-least-once). Exactly-once *effects* need idempotent processing, or a transaction that covers both the output and the offset commit.
