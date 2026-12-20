# Benchmarks

Method and tooling for measuring the StreamCore engine, as decided in [ADR-0021](../adr/0021-benchmarks-and-profiling.md). Published runs are in [`results/`](results/). The engine is experimental; results describe this engine on the machine named in each result file and nothing else. There are **no comparisons to Kafka or any other system**.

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

CI runs `./gradlew :bench:jmh -Pbench.smoke` after the build to prove every suite runs. Shared runners are noisy, so CI numbers are never published.
