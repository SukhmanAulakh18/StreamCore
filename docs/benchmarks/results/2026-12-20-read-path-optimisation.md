# Read path optimisation: one positional read per chunk (candidate 1)

Implements candidate 1 of [2026-12-20-sandbox-vm.md](2026-12-20-sandbox-vm.md) under the optimisation rule of [ADR-0021](../../adr/0021-benchmarks-and-profiling.md): profile first, same benchmark before and after, unchanged correctness tests. Raw JMH JSON (proxy host/port values replaced by `<set>`, nothing else edited): [before](2026-12-20-read-path-optimisation-before.json), [after](2026-12-20-read-path-optimisation-after.json). All numbers below are copied from those files or from JFR summaries produced in the same session. Same sandbox VM as the first run; results describe this engine on this machine only.

## Change

`Segment.read` no longer does two `pread`s and allocates a buffer per record. It reads a chunk into a buffer local to the call (reads are concurrent under the read lock, so it is never a field), parses as many whole records as fit (`RecordFormat.read(ByteBuffer, start, size)`), compacts and refills for the remainder, and grows the buffer only for a record bigger than it. Stop rules (`endOffset`, `maxBytes`, "at least one record"), CRC32C on every record, the exceptions and the corrupt-tail handling are unchanged. Key and value arrays are still copied per record (records escape to callers).

**Chunk size:** `min(64 KiB, maxBytes + indexIntervalBytes, bytes left in the segment)`. The `indexIntervalBytes` term is there because a random read must skip up to one index interval of records between the index entry and the wanted offset, whatever `maxBytes` is; with `maxBytes` = 1 and the default 4 KiB interval a single-record read is one `pread` of about 4 KiB, where the old code issued about 2 x 20 small reads for the same bytes. The cap is 64 KiB, so a read never pulls more than 64 KiB (at a 64 KiB index interval a random read reads at most 64 KiB where the old code read on average 32 KiB spread over many syscalls; not measured here, only 4096 was run).

## Environment

`scripts/bench-env.sh` output (benchmark dir `bench/build/tmp/jmh`, the forked JVMs' temp dir; proxy values redacted):

```json
{
  "cpuModel": "Intel(R) Xeon(R) Processor @ 2.30GHz",
  "cores": 4,
  "memoryKiB": 16473124,
  "virtualization": "docker",
  "os": "Ubuntu 24.04.5 LTS",
  "kernel": "6.18.44-fc-v3140",
  "java": "openjdk version \"21.0.13.1\" 2026-11-17;OpenJDK Runtime Environment (build 21.0.13.1+2-1-24.04.1-Ubuntu);OpenJDK 64-Bit Server VM (build 21.0.13.1+2-1-24.04.1-Ubuntu, mixed mode, sharing)",
  "JAVA_TOOL_OPTIONS": "-Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts -Djavax.net.ssl.trustStoreType=JKS -Dhttps.proxyHost=<set> -Dhttps.proxyPort=<set> -Dhttp.nonProxyHosts=<set> -Djdk.http.auth.tunneling.disabledSchemes= -Djdk.http.auth.proxying.disabledSchemes=",
  "_JAVA_OPTIONS": "-XX:+UnlockDiagnosticVMOptions -XX:DisableIntrinsic=_base64_encodeBlock,_base64_decodeBlock",
  "benchmarkDir": "/home/user/streamcore/bench/build/tmp/jmh",
  "filesystemType": "ext4",
  "device": "/dev/vda",
  "mountOptions": "rw,relatime,discard,nobarrier,no_prefetch_block_bitmaps,resv_strict,resuid=65534,resgid=65534",
  "gitCommit": "822a09c48b49b9ea59d83f56aa529351c8a7bfed",
  "workingTreeDirty": true,
  "date": "2026-12-20T21:06:09Z"
}
```

`gitCommit` is the parent commit; the working tree contained the change under test (and, for "before", only the `-Pbench.forks` option in `bench/build.gradle.kts`).

## Commands

Identical for before and after (before: engine code of the parent commit; after: with the change). 2 forks, 3 x 3 s warm-up + 5 x 3 s measurement per fork, throughput mode, JMH 1.37, Java 21.0.13.1, no `-Xmx`/GC flags, 16 MiB segments, `OS_PAGE_CACHE` data written just before reading, so the page cache is hot.

```bash
./gradlew :bench:jmh --rerun --no-daemon -Pbench.forks=2 -Pbench.include='ReadPathVariantsBench' \
  -Pbench.params='recordSize=100,1024' -Pbench.result=$PWD/bench/build-out/<before|after>-variants.json
./gradlew :bench:jmh --rerun --no-daemon -Pbench.forks=2 -Pbench.include='ReadBench' \
  -Pbench.params='indexInterval=4096' -Pbench.result=$PWD/bench/build-out/<before|after>-read.json
# JFR (separate run, 1 fork as annotated; scores not used)
./gradlew :bench:jmh --rerun --no-daemon -Pbench.include='ReadPathVariantsBench|ReadBench' \
  -Pbench.params='recordSize=100;indexInterval=4096' -Pbench.profilers=jfr:dir=$PWD/bench/build-out/jfr-<before|after>
scripts/jfr-summary.py <profile.jfr> --top 6 --focus io.github
```

`-Pbench.forks=N` is new in this change (overrides `@Fork`). The first run had 1 fork; these have 2, so the margins are narrower.

## Results

Scores are operations per second (a scan of the 64 MiB log for the scan rows, one record for `randomRead`), with the 99.9% JMH error over 2 forks x 5 iterations.

| Benchmark | Before | After | After / before | Intervals overlap |
|---|---|---|---|---|
| `engineLogRead`, 100 B | 3.196 +- 0.371 | 20.466 +- 1.159 | 6.40x | no |
| `engineLogRead`, 1 KiB | 12.853 +- 1.947 | 26.963 +- 2.201 | 2.10x | no |
| `ReadBench.sequentialScan` (index 4096, 100 B) | 3.338 +- 0.149 | 20.503 +- 1.381 | 6.14x | no |
| `ReadBench.randomRead` (index 4096, 100 B) | 92,832.113 +- 6,892.837 | 321,415.629 +- 20,767.341 | 3.46x | no |
| `channelReusedBuffer`, 100 B (benchmark-only, unchanged code) | 32.575 +- 2.387 | 33.076 +- 3.358 | 1.02x | yes |
| `channelReusedBuffer`, 1 KiB | 43.622 +- 3.226 | 42.473 +- 5.454 | 0.97x | yes |
| `mmap`, 100 B (unchanged code) | 46.077 +- 2.620 | 44.872 +- 4.710 | 0.97x | yes |
| `mmap`, 1 KiB | 63.832 +- 5.715 | 58.984 +- 3.707 | 0.92x | yes |

The unchanged reference readers (`channelReusedBuffer`, `mmap`) stayed within error of their first-run values and of each other before/after, which is the control that the machine did not drift. The engine now reads at about 62% (100 B) and 63% (1 KiB) of the reused-buffer channel reader, up from 10% and 29%. The remaining gap is the per-record `Record`/key/value allocation and the per-record CRC object, which the reference reader shares; the mmap reader is still faster (it avoids the copy from the page cache).

## Profiles (JFR, 20 ms sampling, recordSize 100 / index 4096)

Sample counts are comparable only within one profile; allocation weights are sampled and scale with throughput (the "after" runs do more work per second, so the totals are not comparable, only the shares).

| | Before | After |
|---|---|---|
| `engineLogRead` native samples | 379; `pread0` 98.2% | 178; `pread0` 95.5% |
| `engineLogRead` Java samples | 3 (almost all time was in syscalls) | 161: `RecordFormat.read(ByteBuffer,int,int)` 36.0% (CRC32C inlined), `RecordFormat.read(ByteBuffer)` 19.9%, `HeapByteBuffer.<init>` 9.9% |
| `engineLogRead` allocation sites | `Segment.readRecordAt` 71.9% (per-record buffer), `RecordFormat.read` 26.0% | `Segment$Chunk.<init>` 67.3% (one 64 KiB buffer per call), `RecordFormat.read` 29.7% (key/value arrays) |
| `randomRead` native samples | 391; `pread0` 98.0% | 264; `pread0` 95.8% |
| `randomRead` Java samples | 6 | 17 (`HeapByteBuffer.<init>`, channel begin/end, `Record.<init>`) |
| `randomRead` allocation sites | `readRecordAt` 68.2%, `RecordFormat.read` 30.5% | `RecordFormat.read` 62.1%, `Chunk.<init>` 37.6% |

Reading: the work moved from the kernel boundary (hundreds of thousands of tiny `pread`s) to Java code that parses and checksums records, which is what a log reader should spend time on. The chunk buffer allocation is now the largest allocation in a scan, but it is one buffer per 64 KiB read call instead of one per record. For a random single-record read the chunk is about 4 KiB. Buffer reuse across calls was not tried (it would need a per-thread or pooled buffer; candidate for later if it shows up).

## Decision (ADR-0021 rule)

Merged: the gain is outside the error margins at every engine row (the intervals do not overlap and the ratios are 2.1x to 6.4x), the engine unit and property tests pass unchanged, and new tests cover the edge cases (`ReadPathTest`: record straddling chunks at many budgets and start offsets, a record larger than the 64 KiB cap, a budget smaller than the first record, a segment read stopping at `endOffset` inside a chunk, corruption in the middle of a chunk, four reader threads against one appender compared with a single-threaded reference). Random reads did not regress; they improved 3.46x.

## Not covered

Only index interval 4096 was run for `ReadBench` (1024 and 65536 were not re-measured; the 64 KiB interval case is argued above, not measured). Cold (uncached) reads, concurrent-reader throughput and the end-to-end fetch workload of the load generator were not measured. One sandbox VM, 4 vCPUs, 2 forks.
