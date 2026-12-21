# ADR-0021: Benchmarks with JMH and an open-loop load generator; optimise only what a profile shows

## Status
Accepted (2026-12-20). Implemented in Phase 6.

## Context
Phase 6 must answer "how fast is the engine, and where does the time go" with numbers that can be trusted and reproduced. The contributor guide forbids fabricated numbers and requires every result to publish its environment. Two common failures shape this decision:
- **Microbenchmark artefacts**: dead-code elimination, constant folding, missing warm-up, and timing with `System.nanoTime()` loops.
- **Coordinated omission**: a closed-loop load generator waits for each response before sending the next request. When the server stalls, the generator stops sending, and the stall disappears from the latency distribution.

The engine has known suspects (from reading the code, not from measurement): a fresh buffer and two positional reads per record on the read path, a new `CRC32C` per record, and per-call lists on the append path. None of them may be changed on suspicion alone.

## Options considered
1. Hand-written timing loops in tests
2. JMH for microbenchmarks plus an open-loop load generator with HdrHistogram for end-to-end latency
3. An external tool (for example a Kafka benchmark tool) against the wire protocol

## Decision
Option 2.
- **Module `bench/`** with JMH through the `me.champeau.jmh` Gradle plugin (versions pinned in the catalog). Suites:
  - **Append:** record size (100 B, 1 KiB, 16 KiB) × batch size (1, 16, 256) × flush policy. `EVERY_APPEND` results measure the disk's fsync, so they are reported separately and labelled with the filesystem and device.
  - **Read:** sequential scan versus indexed random reads, and index interval (1 KiB, 4 KiB, 64 KiB) against lookup cost and index size.
  - **FileChannel versus mmap:** a benchmark-only mmap reader over the same segment files. The engine is not changed unless the numbers justify it.
  - **Buffer reuse:** allocation per record versus a reused buffer, as benchmark-only variants of the read path.
  - **CRC32C:** cost per record size, and a new instance versus a reused one.
  - Every benchmark consumes its results through a `Blackhole`, uses forks ≥ 1 and explicit warm-up, and reports the error from JMH.
- **Module `loadgen/`**: an open-loop generator over the wire protocol (`StreamCoreClient`, one client per connection). Requests are scheduled at a fixed rate, and latency is measured from each request's **intended** start time, not from when it was actually sent. Latencies go into HdrHistogram, together with a corrected and an uncorrected histogram so the difference is visible. Workloads are produce, fetch and mixed, with configurable connections, rate, record size, duration and warm-up. Output: an HdrHistogram log, a JSON summary (percentiles up to p99.99 and max, achieved versus target rate, errors and overload rejections) and the environment.
- **Profiling:** JFR is used for CPU sampling and allocation profiles. It needs no kernel privileges and is used for every published profile. async-profiler is optional: it needs `perf_event_paranoid` ≤ 1 or root, and the run says when it was unavailable. Profiles are summarised in the results (top frames and allocation sites). Raw `.jfr` files are not committed.
- **Environment capture:** one script records CPU model, cores, memory, OS and kernel, JVM version and flags (including inherited `JAVA_TOOL_OPTIONS` and `_JAVA_OPTIONS`), filesystem and device, flush policy, record size, duration and the commit. Every published result embeds that record.
- **Results** live in `docs/benchmarks/` (method, how to run, and one dated file per run), together with the hardware they ran on. CI runs every benchmark and the load generator in a smoke mode: one short iteration, to prove they run. CI numbers are never published as results, because shared runners are noisy.
- **Optimisation rule:** a change for speed lands only with a profile that shows the hotspot, before and after numbers from the same environment and benchmark, and unchanged correctness tests. A change whose gain is inside the error bars is not merged.
- **No comparisons to Kafka.** The engine is experimental and is not described as Kafka-compatible or production-ready. Results describe this engine on the stated machine and nothing else.

## Reasons
- JMH handles warm-up, forking, dead-code elimination and statistics, which hand-written loops get wrong.
- Open-loop scheduling with intended start times is the standard correction for coordinated omission. Keeping both histograms makes the effect visible, which also teaches it.
- JFR works in containers and in this sandbox without extra privileges. async-profiler adds native frames when the kernel allows it.

## Consequences
- Two new modules and new dependencies (JMH, HdrHistogram), added through the version catalog.
- Benchmark runs take minutes, so they stay out of `./gradlew build` except for the smoke mode.
- Published numbers come from one named machine. Readers must re-run them on their own hardware for their own conclusions.
