# Benchmarks

Method and tooling for measuring the StreamCore engine, as decided in [ADR-0021](../adr/0021-benchmarks-and-profiling.md). Published runs are in [`results/`](results/). Every measured result in the repository, including the fault soak and the rules scores, is in one table: [results.md](results.md). The engine is experimental; results describe this engine on the machine named in each result file and nothing else. There are **no comparisons to Kafka or any other system**.

## Method

Micro-benchmarks use [JMH](https://github.com/openjdk/jmh) (Gradle module `bench/`, plugin `me.champeau.jmh`, versions in `gradle/libs.versions.toml`). JMH forks a fresh JVM, warms it up, runs timed iterations and reports a score with a 99.9% confidence interval (`Error`). Every benchmark consumes its result through a `Blackhole`, runs in at least one fork, and has explicit `@Warmup`, `@Measurement` and `@Fork` settings.

Pitfalls avoided:

- **Dead-code elimination / constant folding:** results go to a `Blackhole`; inputs are built in `@Setup` and are not compile-time constants.
- **No warm-up or timing loops by hand:** JMH handles warm-up, iterations and forks. A single fork means fork-to-fork variance is not captured (see each result file).
- **Disk footprint and state carry-over:** every `@State` works in a fresh temp directory that `@TearDown` deletes. Append benchmarks start a fresh log per iteration so segment count and file size do not grow without bound.
- **fsync mixed with CPU cost:** `EVERY_APPEND` results measure the storage device, so they live in a separate suite (`FsyncAppendBench`) and are always reported with the filesystem and device.
- **Cold versus hot data:** read suites read data that was just written, so it is in the OS page cache. They measure CPU and syscall cost, not the disk. They say nothing about cold reads.

## Suites

All in `bench/src/jmh/java/io/github/sukhmanaulakh18/streamcore/bench/`. "Record size" is the **value** size; every record also has an 8-byte key and a 34-byte on-disk header. Besides the primary score (operations per second), each suite reports `records` and `bytes` (key + value) per second as JMH secondary results.

| Suite | Measures | Parameters |
|---|---|---|
| `AppendBench` | `Log.append(List)` with `OS_PAGE_CACHE`; one operation is one call of `batch` records | recordSize 100 / 1024 / 16384 x batch 1 / 16 / 256 |
| `FsyncAppendBench` | the same with `EVERY_APPEND` (fsync per call); measures the disk | recordSize 100 / 1024 x batch 1 / 16 / 256 |
| `ReadBench` | `Log.read`: a full sequential scan (64 KiB chunks) and single random-offset reads over a 64 MiB log | indexInterval 1024 / 4096 / 65536; the setup prints the index size (`INDEXSIZE` lines) |
| `ReadPathVariantsBench` | a full scan of a 64 MiB log via `Log.read`, a benchmark-only `FileChannel` reader with one reused buffer and CRC32C instance, and a benchmark-only mmap reader | recordSize 100 / 1024 |
| `Crc32cBench` | CRC32C over the checksummed range of a record: new instance per call (what the engine does) vs a reused instance | size 134 / 1058 / 16418 / 65536 bytes |

The benchmark-only readers (`bench/src/main/java/.../SegmentScanner.java`) parse the on-disk segment format directly (v1, see [storage-format.md](../engine/storage-format.md)); the engine's visibility is not widened and no engine code is changed. They depend on that format and on complete, flushed segments, and `SegmentScannerTest` checks that each returns records equal to `Log.read` for the same files (including records that straddle the read window and records larger than it). They read sequentially and ignore the `.index` file, so they say nothing about random reads. They still allocate a `Record` plus key and value arrays per record, as the engine does, so the difference isolates the I/O strategy, buffer reuse and CRC instance reuse.

## Running

```bash
# Full run (about 15-20 minutes on the machine in results/): all suites, JSON output
./gradlew :bench:jmh --no-daemon -Pbench.result=$PWD/bench/build-out/full.json

# More forks than the annotation (tighter fork-to-fork error): -Pbench.forks=2
# One suite or benchmark (regex), e.g. only the read-path variants
./gradlew :bench:jmh --no-daemon -Pbench.include='ReadPathVariantsBench'

# Smoke run: 1 fork, 1 warm-up and 1 measurement iteration of ~100 ms. Proves the suites run (CI does this).
# The numbers it prints mean nothing and must never be published.
./gradlew :bench:jmh --no-daemon -Pbench.smoke
```

Gradle treats an unchanged `:bench:jmh` as up to date; add `--rerun` to force a run. `./gradlew build` compiles the benchmarks and runs the bench unit tests only; it never runs a benchmark. Benchmark data goes to the JVM temp dir; set `-Dbench.dir=/path` (for example through `-Pbench.jvmArgs=-Dbench.dir=/path`) to use another disk, and give the same directory to the environment script.

Record the environment next to every result:

```bash
scripts/bench-env.sh /tmp   # JSON: CPU, cores, memory, OS, kernel, java -version, JVM flags incl. JAVA_TOOL_OPTIONS and _JAVA_OPTIONS,
                            # filesystem type, device and mount options of the benchmark dir, git commit, date
```

Proxy host and port values in JVM options are replaced by `<set>`.

## Load generator

`loadgen/` is an open-loop load generator that talks to a running engine server over the real wire protocol, to measure latency under a fixed offered load (the JMH suites above measure the in-process log, not the server).

**Coordinated omission** is what happens when a load generator waits for each response before sending the next request: when the server stalls, the generator quietly stops sending, so the requests that *would* have been issued during the stall are never measured and the percentiles look far better than any client would experience. This tool avoids it by fixing the *intended* start time of every request in advance (a per-connection schedule of `rate / connections` requests per second), sending late requests back to back, and measuring latency from the intended start, not from when the request was actually sent.

Each connection has its own platform thread (the client is synchronous, so the thread blocks on the round trip; platform threads give the most precise timed parking, virtual threads would add scheduler jitter to the timestamps). Warm-up requests are not recorded. Latencies of failed requests are never mixed into the latency histograms; errors and `OVERLOADED` rejections are counted separately. If the achieved rate (requests completed during the measured window per second) is below 95% of the target, the run is marked `saturated`; requests that could not be sent within 10 s after the window ends are counted as `dropped`.

```bash
# server as a separate process (the engine's ServerMain always uses EVERY_APPEND; LoadGenServer takes a flush policy)
./gradlew :loadgen:installDist
java -cp 'loadgen/build/install/loadgen/lib/*' io.github.sukhmanaulakh18.streamcore.loadgen.LoadGenServer \
  --data-dir /tmp/lg-data --port 7171 --flush-policy OS_PAGE_CACHE &

# load: 60 s measured after 10 s warm-up, 4 connections, 1 KiB records, 5000 req/s in total
./gradlew :loadgen:run --args="--port 7171 --topic t --create-topic --workload produce --rate 5000 \
  --connections 4 --record-bytes 1024 --duration 60s --warmup 10s --out /tmp/lg-out"

# convenience / CI smoke: the server runs inside the load generator JVM (shares CPU, heap and GC; not for publishing)
./gradlew :loadgen:smoke
```

Options: `--host --port --topic --partitions --workload produce|fetch|mixed --rate --connections --record-bytes --batch --duration --warmup --out [--create-topic] [--prefill N] [--embedded-server <dir> --flush-policy ...]`. `--rate` is the total over all connections. `mixed` alternates produce and fetch per connection; `fetch` with `--create-topic` first prefills 10,000 records per partition (`--prefill` overrides), then tails each partition and starts over at offset 0 when it reaches the end.

Output in `--out`: `summary.json` (config, `scripts/bench-env.sh` output or a note that it was unavailable, p50/p90/p99/p99.9/p99.99/max in **microseconds** for both histograms, counts, errors, rejections, achieved rate, `saturated`), and `latency-corrected.hlog` / `latency-uncorrected.hlog` (HdrHistogram interval logs, one interval per second, values in microseconds, 3 significant digits, highest trackable 60 s).

Failed requests (errors, `OVERLOADED` rejections) and fetches that return no records (`emptyReads`) are not successes: they are excluded from the latency histograms and from the achieved rate, and `saturated` is also set when any error or rejection occurred. `summary.json` reports `errors` and `errorRate` (errors / requests attempted in the measured window). The process exits 1 when `errorRate` exceeds `--max-error-rate` (default `0.01`, i.e. 1%) or no request succeeded. `--read-timeout` (default `10s`) bounds each connect and read, so a server that accepts connections but never answers produces errors instead of a hang; after the grace period the workers are interrupted, joined with a deadline, and any still stuck are counted as errors.

How to read them: **corrected** = completion minus *intended* start; this is what a client with that arrival pattern experiences, including time spent waiting behind a slow request. **uncorrected** = completion minus *actual* send; this is the service time of the request alone and is what a closed-loop tool would report. At a rate the server sustains, the two are close. When they diverge (corrected much larger), the system was not keeping up, and the uncorrected numbers hide it. Report the corrected ones.

Plot or summarise the `.hlog` files with the HdrHistogram tools: `HistogramLogProcessor` (in the HdrHistogram jar) turns a log into percentile-distribution `.hgrm` files, which [HdrHistogram's plotter](https://hdrhistogram.github.io/HdrHistogram/plotFiles.html) draws. The load generator itself is CPU-hungry and, run on the same machine as the server, competes with it; see the limitations in each result file.

## Profiling

JFR is used for every published profile (no kernel privileges needed). With JMH 1.37:

```bash
./gradlew :bench:jmh --no-daemon -Pbench.include='ReadPathVariantsBench' -Pbench.profilers=jfr
```

JMH writes one `profile.jfr` per benchmark under the fork's temp directory (see the `JFR` lines in the run output). Summarise one with:

```bash
scripts/jfr-summary.py path/to/profile.jfr --top 15          # top CPU self frames and allocation sites
```

Raw `.jfr` files are never committed (`*.jfr` is git-ignored); the summary goes into the result file. A profiled run perturbs the numbers slightly, so published scores come from an unprofiled run. async-profiler is optional and needs `perf_event_paranoid` <= 1 or root; a result file says when it was not used.

## Optimisation rule

A change made for speed lands only with (1) a profile that shows the hotspot, (2) before and after numbers from the same environment and the same benchmark, and (3) unchanged correctness tests. A gain inside the error bars is not merged. Suspicions from reading code, including the ones listed in a result file's "candidates" section, are not evidence.

## CI

CI runs `./gradlew :bench:jmh -Pbench.smoke` and `./gradlew :loadgen:smoke` after the build to prove every suite and the load generator run. Shared runners are noisy, so CI numbers are never published.
