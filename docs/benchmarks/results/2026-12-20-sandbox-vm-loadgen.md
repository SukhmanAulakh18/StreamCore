# Load generator results: 2026-12-20, sandbox VM

First published runs of the open-loop load generator (`loadgen/`, method in the [README](../README.md#load-generator), [ADR-0021](../../adr/0021-benchmarks-and-profiling.md)). Raw outputs: [`loadgen-2026-12-20/`](loadgen-2026-12-20/), one directory per run with `summary.json` and both `.hlog` files (all under 100 KB, so all are kept). Every number below is copied from those `summary.json` files or from the tool's stdout. Proxy host/port values in the recorded JVM options were redacted to `<set>` by `scripts/bench-env.sh` itself.

**Read this first.** One run per rate, 60 s measured, on a shared 4-vCPU guest where the load generator and the server compete for the same CPUs. These numbers describe this engine, on this machine, on this day, and say nothing about other hardware or about any other system.

## Environment

Output of `scripts/bench-env.sh` (embedded in each `summary.json`; `benchmarkDir` there is the load generator's output directory, not the server's data directory `/tmp/lg-data/srv`, which is on the same ext4 device `/dev/vda`):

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
  "filesystemType": "ext4",
  "device": "/dev/vda",
  "mountOptions": "rw,relatime,discard,nobarrier,no_prefetch_block_bitmaps,resv_strict,resuid=65534,resgid=65534",
  "workingTreeDirty": true
}
```

(`gitCommit`, `date` and `benchmarkDir` differ per run and are in each `summary.json`; the tree was dirty because `loadgen/` was not yet committed.) No `-Xmx` or GC flags on either JVM (JVM defaults on 16 GiB). Server: `LoadGenServer` (`loadgen/`), a separate JVM, engine defaults except `OS_PAGE_CACHE` (no fsync on append), 1 topic of 1 partition per run, fresh data directory and fresh server process per run.

## Commands

```bash
./gradlew :loadgen:installDist
CP='loadgen/build/install/loadgen/lib/*'
for r in 5000 17500 30000 40000; do
  rm -rf /tmp/lg-data/srv
  java -cp "$CP" io.github.sukhmanaulakh18.streamcore.loadgen.LoadGenServer \
       --data-dir /tmp/lg-data/srv --port 7171 --flush-policy OS_PAGE_CACHE &   # then: sleep 3
  java -cp "$CP" io.github.sukhmanaulakh18.streamcore.loadgen.LoadGen --port 7171 --topic run$r --create-topic \
       --workload produce --rate $r --connections 4 --record-bytes 1024 --batch 1 --duration 60s --warmup 10s \
       --out docs/benchmarks/results/loadgen-2026-12-20/produce-$r
  kill %1
done
```

Workload: produce, 1 record per request, 1 KiB value + 8-byte key, 4 connections, 1 partition, `OS_PAGE_CACHE`, 10 s warm-up (excluded) + 60 s measured. Rates are totals across the 4 connections.

## Finding the saturation point (not committed)

Before the real runs, 8 s runs (2 s warm-up) with the same settings were used to find where the achieved rate stops following the target. Their output was left in `/tmp` and is not committed; the numbers here are from the console output.

| target req/s | achieved req/s | note |
|---|---|---|
| 2,000 | 2,000.0 | |
| 5,000 | 5,000.0 | |
| 10,000 | 10,000.1 | |
| 20,000 | 19,999.6 | |
| 40,000 | 31,641.4 | saturated |
| 60,000 | 34,934.6 | saturated |
| 80,000 | 28,246.3 | saturated, 203,510 requests dropped |
| 120,000 | 31,944.6 | saturated, 637,639 requests dropped |

Between 20,000 and 40,000 req/s the achieved rate stops growing; the ceiling in this setup is roughly 30,000-35,000 req/s (1 KiB, 4 connections, client and server on the same 4 vCPUs). The ramp is short and each point is a single run, so the ceiling is approximate. The four 60 s runs use about 15%, 50%, 85% and 115% of 35,000.

## Results

Latencies in microseconds. "Corrected" = completion minus intended start; "uncorrected" = completion minus actual send.

| target req/s | achieved req/s | saturated flag | successes | errors | rejections | dropped |
|---|---|---|---|---|---|---|
| 5,000 | 5,000.0 | no | 300,000 | 0 | 0 | 0 |
| 17,500 | 17,500.3 | no | 1,050,002 | 0 | 0 | 0 |
| 30,000 | 29,212.8 | no (97.4% of target) | 1,800,005 | 0 | 0 | 0 |
| 40,000 | 29,906.2 | **yes** (74.8%) | 2,044,390 | 0 | 0 | 355,610 |

| target req/s | histogram | p50 | p90 | p99 | p99.9 | p99.99 | max |
|---|---|---|---|---|---|---|---|
| 5,000 | corrected | 175 | 216 | 385 | 28,191 | 38,047 | 41,055 |
| 5,000 | uncorrected | 101 | 130 | 210 | 828 | 3,525 | 40,991 |
| 17,500 | corrected | 194 | 297 | 24,063 | 38,623 | 42,207 | 43,519 |
| 17,500 | uncorrected | 120 | 188 | 284 | 940 | 3,131 | 42,751 |
| 30,000 | corrected | 1,882,111 | 2,293,759 | 2,539,519 | 2,578,431 | 2,582,527 | 2,582,527 |
| 30,000 | uncorrected | 126 | 197 | 292 | 868 | 3,125 | 42,079 |
| 40,000 | corrected | 11,485,183 | 17,793,023 | 18,808,831 | 18,923,519 | 18,939,903 | 18,956,287 |
| 40,000 | uncorrected | 122 | 187 | 274 | 676 | 2,475 | 44,127 |

## What the runs show

- **Coordinated omission, concretely.** At 40,000 req/s the uncorrected p99 is 274 us and looks healthy, while the corrected p50 is 11.5 s: the system was offered more than it could take, requests queued behind the schedule, and a closed-loop tool would have reported only the 274 us. The 30,000 req/s run shows the same effect (uncorrected p99 292 us, corrected p50 1.9 s). The corrected latency of a request in a persistent backlog grows roughly linearly with time; these values are bounded only by the 60 s window, not by anything in the engine.
- **The 95% rule alone missed one overloaded run.** At 30,000 req/s the achieved rate was 97.4% of target, so the `saturated` flag was not set, yet the run was clearly beyond capacity (corrected p50 of 1.9 s, i.e. a growing backlog). The corrected histogram is the reliable signal; treat a corrected p50 far above the uncorrected p50 as saturation whatever the flag says. (Possible follow-up: also flag runs whose tail intended-vs-sent lag keeps growing.)
- **Below saturation** (5,000 and 17,500 req/s) the corrected median is 175-194 us against an uncorrected 101-120 us. The difference of about 70 us is queueing behind another request on the same connection thread and timer wake-up latency, not server time.
- **A rare pause of about 40 ms appears in every run** (max 41-44 ms in both histograms; p99.9 and above in the corrected histogram at 5,000 req/s, p99 at 17,500 req/s). It shows up in the uncorrected max too, so it is a real stall of one request in the client-server path; at 17,500 req/s the requests scheduled behind it push the corrected p99 to 24 ms. Its cause was **not investigated** (candidates: a GC pause in either JVM, segment roll or page-cache writeback in the server, host scheduling). No claim is made.
- No errors and no `OVERLOADED` rejections occurred in any run, including the saturated one: the load was absorbed by the client-side schedule backlog and the server's per-partition queue never overflowed (single partition, 8 MiB queue, 4 connections each with one request in flight).

## Limitations

- Client and server run on the same 4-vCPU guest and compete for CPU; the load generator's 4 busy threads take CPU the server would otherwise use, so the ceiling above is lower than a separate-machine setup would give, and where it sits depends as much on the client as on the engine.
- Loopback network only; no real network latency, loss or NIC effects. Everything on one machine, one run per rate, no repetition, so there is no variance estimate; the ~40 ms pauses make the high percentiles especially unreliable as point values.
- A shared virtual host (`fc` kernel, `docker` reported by `systemd-detect-virt`) can have noisy neighbours that cannot be ruled out. The mount options include `nobarrier`, so nothing here says anything about fsync cost (`OS_PAGE_CACHE` was used throughout; `EVERY_APPEND` was not run).
- One partition, one topic, one record per request, 1 KiB values, produce only. Fetch and mixed workloads exist and are covered by tests but were not measured here.
- Latency is recorded in whole microseconds; the HdrHistogram has 3 significant digits with a 60 s ceiling (larger values are clamped, none were reached).
- `dropped` requests (saturated run) are requests scheduled inside the window that could not be sent within 10 s after it ended; they are not in the latency histograms, so the corrected tail of an overloaded run is a lower bound.
- The ramp that located saturation used 8 s runs and its raw output is not committed.
