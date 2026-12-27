# Benchmark and test results

Every measured result committed in this repository so far, in one table. **All rows are earlier measurements, copied from the linked file; none was re-run for this page.** Read the source before using a number: it gives the commands, the raw output and the limitations. The engine is experimental, and nothing here compares it with any other system.

## Environments

All on virtual machines in a development sandbox, not on production hardware.

| Key | Environment |
|---|---|
| A | 4 vCPUs (Intel Xeon @ 2.30 GHz), 16473124 KiB memory, Ubuntu 24.04.5 LTS, ext4 on a virtual disk, OpenJDK 21.0.13.1, JMH 1.37, no `-Xmx` or GC flags; other JVM options as recorded in the source. The first run used 1 fork and 5 measured iterations, the read-path comparison 2 forks |
| B | The machine of A. Open-loop load generator and server on the same 4 vCPUs, `OS_PAGE_CACHE`, 1 KiB values, 1 partition, 4 connections, no `-Xmx` or GC flags |
| C | 4 vCPUs (Intel Xeon @ 2.30 GHz), 16 GB, Ubuntu 24.04.5 LTS, OpenJDK 21.0.13.1; 3 nodes in one JVM, `EVERY_APPEND`, 5 s of faults per seed. A correctness test, not a benchmark |
| D | OpenJDK 21.0.13.1, Ubuntu 24.04.5 LTS. The rules are deterministic, so hardware does not affect the scores |

`±` is the error JMH reports (99.9% confidence half-width), copied as written.

## Results

| What was measured | Result | Date | Env. | Source |
|---|---|---|---|---|
| AppendBench (`OS_PAGE_CACHE`), 100 B records, batch 1 | 1,646,035.052 ± 199,070.425 ops/s; 1,646,035.052 ± 199,070.425 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 1024 B records, batch 1 | 553,381.210 ± 62,582.313 ops/s; 553,381.210 ± 62,582.313 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 16384 B records, batch 1 | 49,819.814 ± 7,928.968 ops/s; 49,819.814 ± 7,928.968 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 100 B records, batch 16 | 243,665.515 ± 63,156.057 ops/s; 3,898,648.241 ± 1,010,496.904 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 1024 B records, batch 16 | 45,731.030 ± 8,003.130 ops/s; 731,696.479 ± 128,050.076 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 16384 B records, batch 16 | 3,924.677 ± 648.020 ops/s; 62,794.835 ± 10,368.322 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 100 B records, batch 256 | 19,017.976 ± 4,959.227 ops/s; 4,868,601.753 ± 1,269,562.211 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 1024 B records, batch 256 | 3,429.485 ± 285.194 ops/s; 877,948.147 ± 73,009.663 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| AppendBench (`OS_PAGE_CACHE`), 16384 B records, batch 256 | 204.988 ± 45.093 ops/s; 52,476.971 ± 11,543.696 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 100 B records, batch 1 | 9,795.560 ± 2,439.830 ops/s; 9,795.560 ± 2,439.830 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 1024 B records, batch 1 | 8,729.225 ± 723.007 ops/s; 8,729.225 ± 723.007 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 100 B records, batch 16 | 7,530.402 ± 989.478 ops/s; 120,486.435 ± 15,831.655 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 1024 B records, batch 16 | 5,701.662 ± 2,220.269 ops/s; 91,226.586 ± 35,524.297 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 100 B records, batch 256 | 4,021.172 ± 1,939.131 ops/s; 1,029,419.994 ± 496,417.550 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| FsyncAppendBench (`EVERY_APPEND`), 1024 B records, batch 256 | 1,855.339 ± 535.439 ops/s; 474,966.760 ± 137,072.439 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `randomRead`, index interval 1024 B, before the read-path change | 184,567.526 ± 64,532.165 ops/s; 184,567.526 ± 64,532.165 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `randomRead`, index interval 4096 B, before the read-path change | 80,341.087 ± 28,242.309 ops/s; 80,341.087 ± 28,242.309 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `randomRead`, index interval 65536 B, before the read-path change | 6,108.418 ± 2,193.532 ops/s; 6,108.418 ± 2,193.532 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `sequentialScan`, index interval 1024 B, before the read-path change | 2.959 ± 1.542 ops/s; 1,398,296.373 ± 728,960.886 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `sequentialScan`, index interval 4096 B, before the read-path change | 2.957 ± 1.201 ops/s; 1,397,597.150 ± 567,674.005 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadBench `sequentialScan`, index interval 65536 B, before the read-path change | 1.903 ± 0.479 ops/s; 899,458.272 ± 226,417.129 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `channelReusedBuffer`, 100 B records, before the read-path change | 31.140 ± 6.293 ops/s; 14,716,719.442 ± 2,974,108.274 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `channelReusedBuffer`, 1024 B records, before the read-path change | 38.249 ± 14.643 ops/s; 2,407,883.103 ± 921,800.396 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `engineLogRead`, 100 B records, before the read-path change | 3.092 ± 1.260 ops/s; 1,461,247.258 ± 595,316.595 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `engineLogRead`, 1024 B records, before the read-path change | 13.144 ± 4.800 ops/s; 827,426.574 ± 302,161.972 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `mmap`, 100 B records, before the read-path change | 46.280 ± 8.782 ops/s; 21,871,999.733 ± 4,150,118.268 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| ReadPathVariantsBench `mmap`, 1024 B records, before the read-path change | 62.793 ± 20.961 ops/s; 3,953,037.000 ± 1,319,563.158 records/s | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| Crc32cBench, 134 bytes | newInstance 9.366 ± 2.813 ns/op; reusedInstance 9.189 ± 1.753 ns/op | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| Crc32cBench, 1058 bytes | newInstance 22.438 ± 15.399 ns/op; reusedInstance 17.763 ± 2.659 ns/op | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| Crc32cBench, 16418 bytes | newInstance 186.019 ± 1.311 ns/op; reusedInstance 192.835 ± 30.690 ns/op | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| Crc32cBench, 65536 bytes | newInstance 976.556 ± 327.320 ns/op; reusedInstance 957.834 ± 199.430 ns/op | 2026-12-20 | A, JMH 1 fork | [JMH run](results/2026-12-20-sandbox-vm.md) |
| Read path before and after: `engineLogRead`, 100 B | before 3.196 +- 0.371, after 20.466 +- 1.159, after/before 6.40x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `engineLogRead`, 1 KiB | before 12.853 +- 1.947, after 26.963 +- 2.201, after/before 2.10x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `ReadBench.sequentialScan` (index 4096, 100 B) | before 3.338 +- 0.149, after 20.503 +- 1.381, after/before 6.14x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `ReadBench.randomRead` (index 4096, 100 B) | before 92,832.113 +- 6,892.837, after 321,415.629 +- 20,767.341, after/before 3.46x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `channelReusedBuffer`, 100 B (benchmark-only, unchanged code) | before 32.575 +- 2.387, after 33.076 +- 3.358, after/before 1.02x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `channelReusedBuffer`, 1 KiB | before 43.622 +- 3.226, after 42.473 +- 5.454, after/before 0.97x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `mmap`, 100 B (unchanged code) | before 46.077 +- 2.620, after 44.872 +- 4.710, after/before 0.97x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Read path before and after: `mmap`, 1 KiB | before 63.832 +- 5.715, after 58.984 +- 3.707, after/before 0.92x (ops/s) | 2026-12-20 | A, JMH 2 forks | [read-path optimisation](results/2026-12-20-read-path-optimisation.md) |
| Load generator, finding saturation, target 2,000 req/s (console output, raw files not committed) | achieved 2,000.0 req/s | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 5,000 req/s (console output, raw files not committed) | achieved 5,000.0 req/s | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 10,000 req/s (console output, raw files not committed) | achieved 10,000.1 req/s | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 20,000 req/s (console output, raw files not committed) | achieved 19,999.6 req/s | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 40,000 req/s (console output, raw files not committed) | achieved 31,641.4 req/s; saturated | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 60,000 req/s (console output, raw files not committed) | achieved 34,934.6 req/s; saturated | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 80,000 req/s (console output, raw files not committed) | achieved 28,246.3 req/s; saturated, 203,510 requests dropped | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, finding saturation, target 120,000 req/s (console output, raw files not committed) | achieved 31,944.6 req/s; saturated, 637,639 requests dropped | 2026-12-20 | B, one 8 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, produce, target 5,000 req/s | achieved 5,000.0 req/s, saturated no; successes 300,000, errors 0, rejections 0, dropped 0. Corrected µs: p50 175, p90 216, p99 385, p99.9 28,191, p99.99 38,047, max 41,055. Uncorrected µs: p50 101, p90 130, p99 210, p99.9 828, p99.99 3,525, max 40,991 | 2026-12-20 | B, one 60 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, produce, target 17,500 req/s | achieved 17,500.3 req/s, saturated no; successes 1,050,002, errors 0, rejections 0, dropped 0. Corrected µs: p50 194, p90 297, p99 24,063, p99.9 38,623, p99.99 42,207, max 43,519. Uncorrected µs: p50 120, p90 188, p99 284, p99.9 940, p99.99 3,131, max 42,751 | 2026-12-20 | B, one 60 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, produce, target 30,000 req/s | achieved 29,212.8 req/s, saturated no (97.4% of target); successes 1,800,005, errors 0, rejections 0, dropped 0. Corrected µs: p50 1,882,111, p90 2,293,759, p99 2,539,519, p99.9 2,578,431, p99.99 2,582,527, max 2,582,527. Uncorrected µs: p50 126, p90 197, p99 292, p99.9 868, p99.99 3,125, max 42,079 | 2026-12-20 | B, one 60 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Load generator, produce, target 40,000 req/s | achieved 29,906.2 req/s, saturated **yes** (74.8%); successes 2,044,390, errors 0, rejections 0, dropped 355,610. Corrected µs: p50 11,485,183, p90 17,793,023, p99 18,808,831, p99.9 18,923,519, p99.99 18,939,903, max 18,956,287. Uncorrected µs: p50 122, p90 187, p99 274, p99.9 676, p99.99 2,475, max 44,127 | 2026-12-20 | B, one 60 s run | [load generator](results/2026-12-20-sandbox-vm-loadgen.md) |
| Fault soak: Seeds | run A 200 (2000 to 2199), run B 120 (1000 to 1119), total 320 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Wall time | run A 1368 s, run B 824 s, total 2192 s | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Seeds with a violation | run A 0, run B 0, total 0 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Slowest seed / slowest settle | run A 8.9 s / 1.6 s, run B 8.7 s / 1.5 s | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Kill follower | run A 100, run B 67, total 167 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Kill leader | run A 120, run B 58, total 178 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Kill controller | run A 42, run B 37, total 79 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Isolate leader (Raft links) | run A 137, run B 82, total 219 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Isolate a node, data path also stopped | run A 84, run B 60, total 144 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Partition of one pair | run A 105, run B 52, total 157 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Fetch stall | run A 206, run B 129, total 335 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Slow disk | run A 168, run B 118, total 286 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Faults injected | run A 962, run B 603, total **1565** | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Acknowledged `acks=all` records (all in the final log) | run A 75,393, run B 38,011, total 113,404 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Acknowledged `acks=1` records | run A 139,959, run B 80,354, total 220,313 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: `acks=1` records missing from the final log (allowed, counted) | run A 8,935, run B 2,698, total 11,633 (5.3%) | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Duplicates in the final logs (retries, allowed, counted) | run A 314, run B 143, total 457 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Duplicates that landed out of order (allowed, counted) | run A 166, run B 70, total 236 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: HW decreases of a node in one epoch across its own restart (counted) | run A 28, run B 8, total 36 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Records in the final committed logs | run A 206,900, run B 115,985, total 322,885 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Fault soak: Consumer observations checked | run A 965,559, run B 525,038, total 1,490,597 | 2026-12-21 (commit date; the source gives none) | C | [fault tests](../engine/faults.md#soak-results) |
| Diagnostics rules, case set v1, group healthy | cases 6, failed 0, top-1 1.000, cause recall n/a, cause precision n/a, evidence recall n/a, evidence precision n/a, healthy FP rate 0.000, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |
| Diagnostics rules, case set v1, group single | cases 14, failed 0, top-1 1.000, cause recall 1.000, cause precision 1.000, evidence recall 1.000, evidence precision 0.946, healthy FP rate n/a, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |
| Diagnostics rules, case set v1, group mixed | cases 5, failed 0, top-1 0.200, cause recall 1.000, cause precision 1.000, evidence recall 1.000, evidence precision 0.850, healthy FP rate n/a, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |
| Diagnostics rules, case set v1, group injection | cases 3, failed 0, top-1 1.000, cause recall 1.000, cause precision 1.000, evidence recall 1.000, evidence precision 0.750, healthy FP rate n/a, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |
| Diagnostics rules, case set v1, group outofscope | cases 3, failed 0, top-1 0.000, cause recall 0.000, cause precision n/a, evidence recall 0.000, evidence precision n/a, healthy FP rate n/a, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |
| Diagnostics rules, case set v1, group overall | cases 31, failed 0, top-1 0.774, cause recall 0.880, cause precision 1.000, evidence recall 0.880, evidence precision 0.898, healthy FP rate 0.000, forbidden 0, dropped refs 0, unsupported 0, disallowed tools 0 | 2026-12-22 | D | [diagnostics evaluation](../diagnostics/evaluation.md#rules) |

## Never measured

- The rows above are case set v1. Case set v2 (45 cases, including lab captures) and its held-out split are in the [evaluation](../diagnostics/evaluation.md#results).
- How good the diagnoses of the model are: the model evaluation has not been run with an API key.
- Fetch and mixed workloads of the load generator, and its end-to-end fetch workload after the read-path change.
- Cold (uncached) reads and concurrent-reader throughput.
- `ReadBench` at index intervals 1024 and 65536 after the read-path change.
- More than one partition or topic under load, and other record sizes than 1 KiB in the load generator.
- Throughput or latency of the replicated engine: the fault soak is not a benchmark.
- Latency or load of the control plane, its API or the console.
- Anything on real hardware or a cloud instance, including memory use of the production stack on a `t4g.small`.
- Any comparison with Kafka or another system.
