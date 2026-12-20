# Benchmark results: 2026-12-20, sandbox VM

First published run of the Phase 6 JMH suites ([method](../README.md), [ADR-0021](../../adr/0021-benchmarks-and-profiling.md)). Raw JMH output: [`2026-12-20-sandbox-vm.json`](2026-12-20-sandbox-vm.json) (the only edit is that proxy host/port values inside the recorded JVM arguments were replaced by `<set>`). Every number below is copied from that file or from the JFR summaries produced in the same session.

**Read this first.** Each benchmark ran in **one fork** with 5 measured iterations, on a shared virtual machine. The `±` values are JMH's 99.9% confidence half-width over those iterations; they are often 10-40% of the score here, and they do not include fork-to-fork variance or noisy neighbours. Differences smaller than the error margins are not findings. These numbers describe this engine on this machine on this day and nothing else.

## Environment

Output of `scripts/bench-env.sh /home/user/streamcore/bench/build/tmp/jmh` (the benchmark data directory, `java.io.tmpdir` of the forked JVMs):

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
  "gitCommit": "17a7ef8d76d0600b765f835f0b54fa796b014b3d",
  "workingTreeDirty": true,
  "date": "2026-12-20T20:22:07Z"
}
```

Notes on that record: `workingTreeDirty` is true because the `bench/` module was not yet committed when the run was made; `gitCommit` is the commit it was built on top of. `virtualization` is what `systemd-detect-virt` reports for the sandbox; the kernel name (`fc`) and the 4 virtual cores suggest a microVM guest. The mount options include `nobarrier` and `discard`, which matters for the fsync results below. The builder started nothing else during the run, but a shared host cannot be ruled out.

## Command

```bash
# full run, all suites (wall time 13 min 59 s, JSON written by JMH)
./gradlew :bench:jmh --rerun --no-daemon -Pbench.result=$PWD/bench/build-out/full.json

# JFR profiles (separate run, restricted parameters; its scores are not used in the tables)
./gradlew :bench:jmh --rerun --no-daemon -Pbench.include='\.AppendBench|ReadPathVariantsBench' \
  -Pbench.params='recordSize=100,1024;batch=16' -Pbench.profilers=jfr:dir=$PWD/bench/build-out/jfr
scripts/jfr-summary.py <profile.jfr> --top 8
```

Settings: JMH 1.37, Java 21.0.13.1, 1 fork, throughput mode (average time for CRC32C); append suites 2 warm-up + 5 measurement iterations of 3 s; read suites 3 warm-up + 5 measurement iterations of 3 s; CRC32C 3 x 2 s warm-up + 5 x 3 s. 64 MiB segments for append, 16 MiB segments for read suites. No `-Xmx`/GC flags were set (JVM defaults on 16 GiB).

## Results

Primary score is operations per second; one operation is one `Log.append(List)` call of `batch` records, one full scan of a 64 MiB log, or one single-record read (see the suite descriptions in the [README](../README.md)). `records/s` and `bytes/s` are JMH secondary results (operations counted per second); bytes are key + value bytes, not on-disk bytes.

### AppendBench (`OS_PAGE_CACHE`, no fsync per append)

| recordSize | batch | benchmark | score (primary) | unit | records/s | bytes/s (key+value) |
|---|---|---|---|---|---|---|
| 100 | 1 | append | 1,646,035.052 ± 199,070.425 | ops/s | 1,646,035.052 ± 199,070.425 | 177,771,785.584 ± 21,499,605.941 |
| 1024 | 1 | append | 553,381.210 ± 62,582.313 | ops/s | 553,381.210 ± 62,582.313 | 571,089,408.688 ± 64,584,947.061 |
| 16384 | 1 | append | 49,819.814 ± 7,928.968 | ops/s | 49,819.814 ± 7,928.968 | 816,646,384.628 ± 129,971,637.299 |
| 100 | 16 | append | 243,665.515 ± 63,156.057 | ops/s | 3,898,648.241 ± 1,010,496.904 | 421,054,010.007 ± 109,133,665.661 |
| 1024 | 16 | append | 45,731.030 ± 8,003.130 | ops/s | 731,696.479 ± 128,050.076 | 755,110,765.869 ± 132,147,678.504 |
| 16384 | 16 | append | 3,924.677 ± 648.020 | ops/s | 62,794.835 ± 10,368.322 | 1,029,332,938.993 ± 169,957,526.566 |
| 100 | 256 | append | 19,017.976 ± 4,959.227 | ops/s | 4,868,601.753 ± 1,269,562.211 | 525,808,989.315 ± 137,112,718.775 |
| 1024 | 256 | append | 3,429.485 ± 285.194 | ops/s | 877,948.147 ± 73,009.663 | 906,042,488.085 ± 75,345,972.082 |
| 16384 | 256 | append | 204.988 ± 45.093 | ops/s | 52,476.971 ± 11,543.696 | 860,202,509.053 ± 189,224,259.050 |

### FsyncAppendBench (`EVERY_APPEND`: the disk, not the engine)

Filesystem ext4 on `/dev/vda`, a virtual disk, mounted with `nobarrier`; see the caveats below.

| recordSize | batch | benchmark | score (primary) | unit | records/s | bytes/s (key+value) |
|---|---|---|---|---|---|---|
| 100 | 1 | append | 9,795.560 ± 2,439.830 | ops/s | 9,795.560 ± 2,439.830 | 1,057,920.492 ± 263,501.679 |
| 1024 | 1 | append | 8,729.225 ± 723.007 | ops/s | 8,729.225 ± 723.007 | 9,008,560.347 ± 746,142.955 |
| 100 | 16 | append | 7,530.402 ± 989.478 | ops/s | 120,486.435 ± 15,831.655 | 13,012,534.979 ± 1,709,818.782 |
| 1024 | 16 | append | 5,701.662 ± 2,220.269 | ops/s | 91,226.586 ± 35,524.297 | 94,145,836.274 ± 36,661,074.130 |
| 100 | 256 | append | 4,021.172 ± 1,939.131 | ops/s | 1,029,419.994 ± 496,417.550 | 111,177,359.385 ± 53,613,095.442 |
| 1024 | 256 | append | 1,855.339 ± 535.439 | ops/s | 474,966.760 ± 137,072.439 | 490,165,696.831 ± 141,458,756.942 |

### ReadBench (engine `Log.read`, data in the page cache)

For `sequentialScan` one operation is a full scan of the 64 MiB log (472,597 records of 100-byte values), so the primary score is scans per second; use the `records/s` column. `randomRead` reads one record at a uniformly random offset.

| indexInterval | benchmark | score (primary) | unit | records/s | bytes/s (key+value) |
|---|---|---|---|---|---|
| 1024 | randomRead | 184,567.526 ± 64,532.165 | ops/s | 184,567.526 ± 64,532.165 | 19,933,292.849 ± 6,969,473.838 |
| 4096 | randomRead | 80,341.087 ± 28,242.309 | ops/s | 80,341.087 ± 28,242.309 | 8,676,837.404 ± 3,050,169.358 |
| 65536 | randomRead | 6,108.418 ± 2,193.532 | ops/s | 6,108.418 ± 2,193.532 | 659,709.093 ± 236,901.504 |
| 1024 | sequentialScan | 2.959 ± 1.542 | ops/s | 1,398,296.373 ± 728,960.886 | 151,016,008.287 ± 78,727,775.687 |
| 4096 | sequentialScan | 2.957 ± 1.201 | ops/s | 1,397,597.150 ± 567,674.005 | 150,940,492.220 ± 61,308,792.549 |
| 65536 | sequentialScan | 1.903 ± 0.479 | ops/s | 899,458.272 ± 226,417.129 | 97,141,493.342 ± 24,453,049.962 |

Index size for the same log (printed by the benchmark setup, 64 MiB of records in 16 MiB segments): index interval 1,024 B gives 472,576 B of `.index` files, 4,096 B gives 130,368 B, 65,536 B gives 8,160 B.

### ReadPathVariantsBench (full scan of a 64 MiB log)

`engineLogRead` is `Log.read` in 64 KiB chunks; `channelReusedBuffer` and `mmap` are benchmark-only readers over the same files (returning equal records, see `SegmentScannerTest`). Sequential reads only.

| recordSize | benchmark | score (primary) | unit | records/s | bytes/s (key+value) |
|---|---|---|---|---|---|
| 100 | channelReusedBuffer | 31.140 ± 6.293 | ops/s | 14,716,719.442 ± 2,974,108.274 | 1,589,405,699.745 ± 321,203,693.554 |
| 1024 | channelReusedBuffer | 38.249 ± 14.643 | ops/s | 2,407,883.103 ± 921,800.396 | 2,484,935,362.563 ± 951,298,008.519 |
| 100 | engineLogRead | 3.092 ± 1.260 | ops/s | 1,461,247.258 ± 595,316.595 | 157,814,703.849 ± 64,294,192.227 |
| 1024 | engineLogRead | 13.144 ± 4.800 | ops/s | 827,426.574 ± 302,161.972 | 853,904,224.624 ± 311,831,155.391 |
| 100 | mmap | 46.280 ± 8.782 | ops/s | 21,871,999.733 ± 4,150,118.268 | 2,362,175,971.122 ± 448,212,772.960 |
| 1024 | mmap | 62.793 ± 20.961 | ops/s | 3,953,037.000 ± 1,319,563.158 | 4,079,534,184.142 ± 1,361,789,179.104 |

### Crc32cBench

| size (bytes) | newInstance (ns/op) | reusedInstance (ns/op) |
|---|---|---|
| 134 | 9.366 ± 2.813 | 9.189 ± 1.753 |
| 1058 | 22.438 ± 15.399 | 17.763 ± 2.659 |
| 16418 | 186.019 ± 1.311 | 192.835 ± 30.690 |
| 65536 | 976.556 ± 327.320 | 957.834 ± 199.430 |

## JFR profiles

Profiled in a separate run with restricted parameters (`batch=16`, `recordSize` 100 and 1024), using JMH's `-prof jfr` (JFR default sampling, 20 ms). The profiled run's scores are not used above. Summaries come from `scripts/jfr-summary.py`; raw `.jfr` files are not committed.

How to read them: JFR reports a thread running Java code (`jdk.ExecutionSample`) and a thread inside a native method such as a `read` or `write` syscall (`jdk.NativeMethodSample`) separately, so both are shown; sample counts are only comparable within one profile, not across profiles. Allocation weights come from `jdk.ObjectAllocationSample`, which samples allocations, so the megabyte figures are sampled weights of a few-second run, not exact totals. Frames in `Segment.append`'s profile for `unlink0` come from `@TearDown` deleting the iteration's files (benchmark overhead outside the measured region). Allocation rows that are not engine code (for example `ConcurrentHashMap$ValuesView.iterator`) have no engine or bench frame on their stack and are attributed to the harness; they are not engine behaviour.

### Engine `Log.read` (ReadPathVariantsBench.engineLogRead), recordSize=100

```
jdk.ExecutionSample: 2 samples; stacks containing io.github.sukhmanaulakh18*: 2
Top 8 self frames:
   50.0%       1  java.nio.Buffer.limit(int)
   50.0%       1  java.nio.channels.spi.AbstractInterruptibleChannel.isOpen()

jdk.NativeMethodSample: 368 samples; stacks containing io.github.sukhmanaulakh18*: 361
Top 8 self frames:
   98.1%     361  sun.nio.ch.UnixFileDispatcherImpl.pread0(FileDescriptor, long, int, long)
    1.1%       4  java.io.FileInputStream.readBytes(byte[], int, int)
    0.8%       3  java.lang.ProcessHandleImpl.waitForProcessExit0(long, boolean)


Allocation samples (jdk.ObjectAllocationSample), total sampled weight 13693.8 MB
Top 8 object classes by sampled weight:
   75.9%     10397.4 MB  byte[]
   12.9%      1767.1 MB  java.nio.HeapByteBuffer
    9.3%      1279.6 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Record
    1.8%       240.2 MB  java.lang.Object[]
    0.1%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ExclusiveNode
    0.0%         0.0 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionNode
    0.0%         0.0 MB  java.util.ArrayList$Itr
    0.0%         0.0 MB  java.lang.String
Top 8 allocation sites (first io.github.sukhmanaulakh18* frame, else top frame):
   72.1%      9872.7 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.readRecordAt(int, int)
   26.1%      3568.3 MB  io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat.read(ByteBuffer)
    1.8%       243.3 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.read(long, long, int, List)
    0.1%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer.tryInitializeHead()
    0.0%         0.0 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.newConditionNode()
    0.0%         0.0 MB  java.util.ArrayList.iterator()
    0.0%         0.0 MB  java.util.ArrayList.grow(int)
    0.0%         0.0 MB  ?
```

### Engine `Log.read`, recordSize=1024

```
jdk.ExecutionSample: 11 samples; stacks containing io.github.sukhmanaulakh18*: 11
Top 8 self frames:
   27.3%       3  java.nio.channels.spi.AbstractInterruptibleChannel.begin()
   18.2%       2  java.nio.channels.spi.AbstractInterruptibleChannel.isOpen()
    9.1%       1  java.util.ArrayList.add(Object, Object[], int)
    9.1%       1  java.nio.channels.spi.AbstractInterruptibleChannel.end(boolean)
    9.1%       1  sun.nio.ch.NativeThreadSet.add()
    9.1%       1  java.lang.Thread.blockedOn(Interruptible)
    9.1%       1  sun.nio.ch.NativeThreadSet.remove(int)
    9.1%       1  sun.nio.ch.Util.offerFirstTemporaryDirectBuffer(ByteBuffer)

jdk.NativeMethodSample: 288 samples; stacks containing io.github.sukhmanaulakh18*: 281
Top 8 self frames:
   97.6%     281  sun.nio.ch.UnixFileDispatcherImpl.pread0(FileDescriptor, long, int, long)
    1.4%       4  java.io.FileInputStream.readBytes(byte[], int, int)
    1.0%       3  java.lang.ProcessHandleImpl.waitForProcessExit0(long, boolean)


Allocation samples (jdk.ObjectAllocationSample), total sampled weight 41686.6 MB
Top 8 object classes by sampled weight:
   99.9%     41650.9 MB  byte[]
    0.0%        18.2 MB  java.util.concurrent.ConcurrentHashMap$Node[]
    0.0%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ExclusiveNode
    0.0%         3.1 MB  java.nio.HeapByteBuffer
    0.0%         3.0 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Record
    0.0%         1.0 MB  java.util.zip.CRC32C
    0.0%         1.0 MB  java.lang.Object[]
    0.0%         0.0 MB  java.util.ArrayList$Itr
Top 8 allocation sites (first io.github.sukhmanaulakh18* frame, else top frame):
   69.0%     28752.4 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.readRecordAt(int, int)
   31.0%     12903.5 MB  io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat.read(ByteBuffer)
    0.0%        18.2 MB  java.util.concurrent.ConcurrentHashMap.initTable()
    0.0%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer.tryInitializeHead()
    0.0%         2.0 MB  io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat.crc(ByteBuffer, int, int)
    0.0%         1.0 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.read(long, long, int, List)
    0.0%         0.0 MB  java.util.ArrayList.iterator()
```

### Engine `Log.append` (AppendBench, batch=16), recordSize=100

```
jdk.ExecutionSample: 4 samples; stacks containing io.github.sukhmanaulakh18*: 4
Top 8 self frames:
   25.0%       1  java.nio.Buffer.nextPutIndex(int)
   25.0%       1  sun.nio.ch.NativeThreadSet.add()
   25.0%       1  sun.nio.ch.NativeThreadSet.remove(int)
   25.0%       1  java.lang.Thread.isInterrupted()

jdk.NativeMethodSample: 585 samples; stacks containing io.github.sukhmanaulakh18*: 578
Top 8 self frames:
   39.8%     233  sun.nio.ch.UnixFileDispatcherImpl.pwrite0(FileDescriptor, long, int, long)
   39.5%     231  sun.nio.ch.UnixFileDispatcherImpl.force0(FileDescriptor, boolean)
   19.5%     114  sun.nio.fs.UnixNativeDispatcher.unlink0(long)
    0.7%       4  java.io.FileInputStream.readBytes(byte[], int, int)
    0.5%       3  java.lang.ProcessHandleImpl.waitForProcessExit0(long, boolean)


Allocation samples (jdk.ObjectAllocationSample), total sampled weight 13990.6 MB
Top 8 object classes by sampled weight:
   68.7%      9607.2 MB  byte[]
   25.7%      3600.0 MB  java.util.concurrent.ConcurrentHashMap$ValueIterator
    2.8%       387.9 MB  java.lang.Object[]
    1.4%       197.8 MB  int[]
    1.0%       144.0 MB  java.nio.HeapByteBuffer
    0.3%        44.3 MB  java.lang.Integer
    0.1%         9.4 MB  java.util.ArrayList
    0.0%         0.0 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ExclusiveNode
Top 8 allocation sites (first io.github.sukhmanaulakh18* frame, else top frame):
   73.0%     10216.8 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Log.append(List)
   25.7%      3600.0 MB  java.util.concurrent.ConcurrentHashMap$ValuesView.iterator()
    0.9%       126.4 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.append(ByteBuffer, long, List)
    0.2%        34.4 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.maybeAddIndexEntry(long, int, int)
    0.1%         9.4 MB  org.openjdk.jmh.runner.BenchmarkHandler.runIteration(BenchmarkParams, IterationParams, boolean, boolean)
    0.0%         2.6 MB  io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat.crc(ByteBuffer, int, int)
    0.0%         1.0 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.<init>(Path, long, LogConfig)
    0.0%         0.0 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer.tryInitializeHead()
```

### Engine `Log.append` (AppendBench, batch=16), recordSize=1024

```
jdk.ExecutionSample: 12 samples; stacks containing io.github.sukhmanaulakh18*: 12
Top 8 self frames:
   33.3%       4  java.nio.HeapByteBuffer.<init>(int, int, MemorySegment)
   25.0%       3  io.github.sukhmanaulakh18.streamcore.engine.log.Log.append(List)
    8.3%       1  java.lang.Thread.blockedOn(Interruptible)
    8.3%       1  java.util.Formatter$FormatSpecifier.checkInteger()
    8.3%       1  java.util.Formatter$FormatSpecifier.conversion(char)
    8.3%       1  sun.nio.ch.FileChannelImpl.force(boolean)
    8.3%       1  java.util.regex.Matcher.<init>(Pattern, CharSequence)

jdk.NativeMethodSample: 699 samples; stacks containing io.github.sukhmanaulakh18*: 693
Top 8 self frames:
   47.4%     331  sun.nio.ch.UnixFileDispatcherImpl.force0(FileDescriptor, boolean)
   29.8%     208  sun.nio.ch.UnixFileDispatcherImpl.pwrite0(FileDescriptor, long, int, long)
   21.6%     151  sun.nio.fs.UnixNativeDispatcher.unlink0(long)
    0.4%       3  java.lang.ProcessHandleImpl.waitForProcessExit0(long, boolean)
    0.4%       3  java.io.FileInputStream.readBytes(byte[], int, int)
    0.3%       2  sun.nio.fs.UnixNativeDispatcher.open0(long, int, int)
    0.1%       1  sun.nio.ch.NativeThread.current0()


Allocation samples (jdk.ObjectAllocationSample), total sampled weight 17214.0 MB
Top 8 object classes by sampled weight:
   99.1%     17057.6 MB  byte[]
    0.6%        97.9 MB  java.nio.HeapByteBuffer
    0.1%        20.3 MB  int[]
    0.1%        19.0 MB  java.lang.Class
    0.1%         9.8 MB  java.lang.Integer
    0.1%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer$ExclusiveNode
    0.0%         0.0 MB  java.util.ArrayList$Itr
Top 8 allocation sites (first io.github.sukhmanaulakh18* frame, else top frame):
   99.1%     17067.4 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Log.append(List)
    0.6%        97.9 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.append(ByteBuffer, long, List)
    0.1%        20.3 MB  io.github.sukhmanaulakh18.streamcore.engine.log.Segment.maybeAddIndexEntry(long, int, int)
    0.1%        19.0 MB  ?
    0.1%         9.4 MB  java.util.concurrent.locks.AbstractQueuedSynchronizer.tryInitializeHead()
    0.0%         0.0 MB  java.util.ArrayList.iterator()
```

### Benchmark-only readers, recordSize=100 (CPU only, for contrast)

`channelReusedBuffer`: 110 Java samples (top self frames `SegmentScanner.decode` 34.5%, `ChannelReused.scan` 14.5%) and 256 native samples of which 96.5% are `pread0`. `mmap`: 587 Java samples (top: `CRC32C.update(ByteBuffer)` 23.3%, `decode` 20.3%, `Mapped.scan` 10.7%, `Unsafe.copyMemory` 10.7%) and 9 native samples. Full output: run the script on a fresh profile.

## What this does and does not show

Does show:
- On this machine, in the page cache, the engine's scan reads about 1,461,247.258 records/s for 100-byte values, and the benchmark-only readers that reuse a buffer read the same files several times faster (table above; compare the error margins).
- Almost all native time in the engine's read profile is `pread0` (one pread per length prefix and one per record body), and most of its sampled allocation is the per-record buffer in `Segment.readRecordAt`.
- Under `OS_PAGE_CACHE` the engine's append profile is mostly `pwrite0` plus the `force0` (fsync) that seals a segment when it rolls (the design flushes sealed segments regardless of policy).
- Larger batches raise records/s under both flush policies; under `EVERY_APPEND` the rate is limited by the fsync, not by the engine.

Does not show:
- **Not a statement about any other hardware, kernel or JVM.** This is a virtualised 4-core guest (Intel Xeon @ 2.30GHz, 16 GiB). Neighbouring guests may have affected any run; one fork per benchmark cannot expose that, and several error margins are large.
- **fsync results reflect this virtual disk.** `EVERY_APPEND` scores measure whatever the hypervisor does with a flush on this `/dev/vda`, mounted `nobarrier`. A real NVMe SSD, a cloud volume or a spinning disk will differ by orders of magnitude. They must not be used to claim a durability cost.
- **Cold reads.** Read suites run against freshly written data in the OS page cache. Nothing here measures disk reads.
- **Single thread, one partition, no network.** There is no contention, no consumers during appends and no wire protocol. End-to-end latency is the job of the load generator (a later milestone), not of these suites.
- **The read-path variants are sequential scans only** and read sealed, flushed segments. Random reads through the index were not benchmarked against the variants.
- **The CRC32C micro-benchmark may understate the cost of `new CRC32C()`.** JIT escape analysis can remove an allocation that does not escape, which it may not do inside the engine. The two columns are within error of each other, so these data do not show an instance-creation cost.
- **Profiles are samples** (20 ms period, a few seconds of Java time in some cases: the append and engine-read profiles have only 2-12 Java execution samples because almost all time is in syscalls). Percentages over a handful of samples are not precise.
- Nothing here is compared with another system, and nothing here says the engine is production-ready.

## Candidates for optimisation

Candidates only; per the optimisation rule (ADR-0021) none may be implemented without a profile of the target, before/after numbers from the same benchmark and unchanged correctness tests. No engine code was changed in this milestone.

1. **Engine read path: two positional reads and a new buffer per record.** *Status: done, see [2026-12-20-read-path-optimisation.md](2026-12-20-read-path-optimisation.md) (6.4x at 100 B, 2.1x at 1 KiB, random reads 3.5x).* Evidence: `pread0` is 98.1% of native samples in the engine read profile (recordSize=100); sampled allocation is dominated by `Segment.readRecordAt` (72.1%, a fresh buffer per record) and `RecordFormat.read` (26.1%, key and value arrays); the benchmark-only reused-buffer reader scans the same files at 31.140 ± 6.293 scans/s against the engine's 3.092 ± 1.260 at 100 B (and 38.249 ± 14.643 vs 13.144 ± 4.800 at 1 KiB). The gap is far outside the error margins for 100 B and just outside them for 1 KiB. Unknown: the gain for random (indexed) reads, which the variants do not cover.
2. **mmap instead of `FileChannel`.** The mmap reader scored 46.280 ± 8.782 scans/s at 100 B against 31.140 ± 6.293 for the reused-buffer channel reader, and 62.793 ± 20.961 vs 38.249 ± 14.643 at 1 KiB: the intervals overlap or nearly overlap, so this is weaker evidence than candidate 1 and it brings mmap's own costs (page-fault behaviour, unmapping, `SIGBUS` on truncation). Do candidate 1 first and re-measure.
3. **Cost of rolling a segment under `OS_PAGE_CACHE`.** In the append profile `force0` called from `Log.roll` is 39.5% (recordSize=100) and 47.4% (recordSize=1024) of native samples. That flush is a deliberate durability rule (sealed segments are always fsynced), so the question is whether it can be taken off the append path (for example a background flush) without weakening any documented guarantee. Caveat: on a different disk this share will be very different.
4. **Index interval for random reads.** Random single-record reads: 184,567.526 ± 64,532.165 ops/s at 1,024 B, 80,341.087 ± 28,242.309 at 4,096 B, 6,108.418 ± 2,193.532 at 65,536 B, for index sizes of 472,576 / 130,368 / 8,160 bytes. This is a trade-off to document rather than a defect; whether to change the 4 KiB default depends on how large the index may grow, which is not measured here.
5. **Append-side allocation.** `Log.append` accounts for 73.0% of sampled allocation weight in the batch=16 profile (the batch buffer, which is proportional to the data written, and the per-call lists). Low priority: the buffer is a copy that must exist, and Java samples are too few to show it costs CPU time.

Not a candidate on this evidence: **per-record `new CRC32C()`**. The new-instance and reused-instance timings are within error of each other at every size measured (see the table), so this suspicion from the ADR is not supported by the micro-benchmark; it could still matter in the engine (see the escape-analysis caveat), so it is only worth re-testing together with candidate 1.
