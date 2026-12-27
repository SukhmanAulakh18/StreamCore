# Faults tolerated and not tolerated (experimental replication)

This is the Phase 7 deliverable: what the replicated engine was tested against, what it guarantees under those faults, and what it does not. It describes the design of [replication.md](replication.md) (ADR-0022). The engine is experimental. It is not production-ready and not Kafka-compatible, and nothing here changes that. A guarantee in this document means "this invariant held in every run listed here"; it is evidence from tests, not a proof.

## How the faults are tested

`FaultTest` (engine test sources, package `cluster`) runs, for each seed:

1. A fresh in-process cluster of 3 nodes with a replicated topic (1 partition, replication factor 3, `min.insync.replicas` 2). Session timeout 1.5 s, replica lag time 1.5 s.
2. A workload: 3 producers with `acks=all` and 1 with `acks=1`, writing values `p<producer>-<seq>`, each batch of 1 to 3 records. A failed or timed out produce is retried with the same values (so retries can duplicate records). Producers find the leader from the cluster's own metadata. Two consumers read from the leader the whole time: one incrementally, one from offset 0 on every pass. A sampler records the high watermark (HW) of every node that is the leader in its own view, every 25 ms.
3. `Nemesis`, a scheduler driven by `java.util.Random(seed)`, over a 5 s fault phase (about 0.15 to 0.8 s between faults, durations 0.7 to 4 s). Faults:
   - **Kill and restart** of a follower, of the current leader, or of the controller (in-process stop of Ratis, sockets and broker, then a restart on the same data). At most one node is down at a time.
   - **Raft link partitions** with `LinkFilter`: one node cut off from both others (the leader, or a random node), or one pair of nodes cut. In the "full" variant of the isolation the other two nodes also stop fetching, so the isolated node cannot replicate either way (the data ports are not proxied).
   - **Data-path stalls**: `pauseFetch` on a node, so it falls behind as a follower.
   - **Slow disk**: `Log.setAppendDelayForTesting`, 40 to 300 ms added to every append of one node's log (leader appends and follower appends alike).
   Faults can overlap (a kill during an isolation, for example), so the cluster sometimes has no majority for a while. Safety must hold then; availability need not.
4. All faults healed and every node restarted, then a settle period until all three nodes are running, the ISR has all three, and every log end and HW is equal (deadline 25 s; failing to converge is a failure).
5. `HistoryChecker` on the recorded history.

Everything is a function of the seed except thread timing: a seed reproduces the schedule (which faults, targets, gaps and durations) and usually, not always, the outcome. A failing run prints the seed, the violations, the offending records and the timeline of injected faults, and writes them to `engine/build/faults/failure-<seed>.txt`.

### What the checker asserts

| Check | Meaning |
|---|---|
| No acknowledged loss | Every `acks=all` record the client saw acknowledged is in the final committed log, at the offset it was acknowledged at. |
| Offsets | Unique, contiguous and monotonic in the final log. |
| Replica agreement | After settle, all replicas hold byte-identical records (offset, timestamp, key, value) up to the final HW, and pass CRC verification. |
| Consumers | No consumer record at or above the HW its own fetch reported, and no record a consumer read that is missing or different in the final committed log. |
| Per-producer order | For acknowledged `acks=all` records of one producer, a higher sequence has a higher offset. |
| HW monotonic | The HW of one node in one leader epoch (and one run of that node) never decreases. No HW ever sampled is above the final HW (committed data does not vanish). |
| No fail-stop | No replica stopped itself because of a violated invariant (for example a truncate below the HW). |

Counted, never asserted: `acks=1` records that are not in the final log, duplicates in the final log (the engine has no idempotent producer), duplicates that landed out of order, and HW decreases of a node in one epoch across a restart of that node. `HistoryCheckerTest` feeds the checker synthetic histories to show it catches each violation above.

## Tolerated

"Minority" means one of three nodes. All evidence is in-process, on loopback (see the not-tolerated list for what that leaves out).

| Fault | Guarantee observed | Evidence |
|---|---|---|
| One node killed and restarted: follower, leader or controller | No acknowledged `acks=all` record lost; replicas identical after healing; the partition elects a new leader from the ISR and the killed node truncates its divergent suffix and rejoins. | `FaultTest` (kills in every seed run: see the soak table), `ReplicationTest` (leader kill with a concurrent `acks=all` producer, divergent old leader), `ClusterTest` |
| Leader or any node cut off from the other two on the Raft links (with or without the data path also cut) | The cut-off leader cannot change the ISR or acknowledge `acks=all`; after healing it truncates and rejoins. No acknowledged loss. | `FaultTest`, `ReplicationTest` (stale-epoch produce to a deposed leader) |
| One pair of nodes partitioned | Cluster stays consistent; same checks. | `FaultTest` |
| Follower stalled or slow (fetch pause, slow disk) | Leaves the ISR after the replica lag time and rejoins when caught up; `acks=all` fails with `NOT_ENOUGH_REPLICAS` while the ISR is below 2. No acknowledged loss. | `FaultTest`, `ReplicationTest` |
| Slow disk on the leader | Appends slow down; `acks=all` still only completes at the HW. No acknowledged loss. | `FaultTest` |
| Consumers during all of the above | Never read at or above the HW, and everything they read is in the final committed log. | `FaultTest` |
| `acks=1` | Not tolerated by design: acknowledged records can be lost on failover. They are counted, not asserted (see the results). | `FaultTest` (counted) |
| Producer retries | Can duplicate records. Counted. | `FaultTest` (counted) |

## Not tolerated, or not tested

| Fault | Status |
|---|---|
| More than one of three nodes lost at once (more than `RF - min.insync.replicas` for data, or a lost Raft majority) | Not tolerated for availability: no controller, metadata frozen, no `acks=all`. Safety under overlapping faults is exercised (the nemesis overlaps a kill and an isolation), but no availability claim is made. |
| All ISR members of a partition lost | The partition stays unavailable. Unclean election is not supported by design. If the last replica to leave the ISR is lost for good, the data is lost. |
| Real process crash, power loss, lost page cache | Not tested. Kills are in-process: file descriptors and threads go away but nothing is half-written and the page cache survives. The flush policy during the soak was `EVERY_APPEND`; other policies (ADR-0006) are not tested with replication. |
| Network faults on the data ports (client and replica fetch traffic) | Not injected. Only the Raft links go through the proxy; replica fetch traffic is cut with `pauseFetch`, which is a clean stop, not a stall mid-frame, a reset, a delay or a reorder. |
| Delay, reordering, duplication or asymmetric loss on any link | Not tested (partitions are symmetric stalls, plus `blockOneWay` which the nemesis does not use). |
| Clock skew and jumps | Not tested. Timeouts use the monotonic clock; record timestamps come from clients. |
| Disk corruption, or a disk that loses fsynced data | Detected only as far as CRC32C and log recovery go (see storage-format.md). Not tested under replication. Silent loss is out of scope (ADR-0022). |
| Retention with lagging followers | A follower whose fetch offset is below the leader's log start never recovers on its own. Not tested. |
| Consumer offsets | Not replicated (local files, ADR-0011): after a failover a consumer group's committed offset is not available on the new leader's node. |
| Idempotent producer | Not implemented: a retry can duplicate records, and duplicates can land out of order. |
| Dynamic membership, replica reassignment, rack awareness | Out of scope. |
| Byzantine faults | Out of scope. |
| More than one partition, more than one topic, more than three nodes | The nemesis runs one partition on three nodes. Other shapes are exercised only by the deterministic tests. |
| Load | The workload is small (hundreds of acknowledged `acks=all` records per second at best). Large batches, large records and long runs are not covered. |
| HW across a restart of a node in the same epoch | Observed, not fixed. The soak counts cases where a node that was the leader in some epoch shows a lower HW in that epoch after a restart of itself. The likely cause is that a restarted node reloads its checkpointed HW (written about every 500 ms) before it recomputes the real one; this was not investigated further. No acknowledged record was lost in the runs below. |

## Soak results

Command: `./gradlew :engine:faultSoak -Pfaults.seeds=200 -Pfaults.firstSeed=2000` (the task runs only `FaultTest`; default 100 seeds). Reproduce one seed: `./gradlew :engine:test --tests '*FaultTest*' -Pfaults.seed=<seed>`. Output: `engine/build/faults/summary.txt` and `seeds.tsv`. The normal `:engine:test` runs 5 seeds (1 to 5) of the same test, about 35 s.

### Environment

| | |
|---|---|
| Hardware | 4 vCPUs (`nproc` 4), Intel Xeon Processor @ 2.30 GHz (virtual machine), 16 GB RAM |
| OS | Ubuntu 24.04.5 LTS, Linux 6.18.44 x86_64 |
| Storage | ext4 on a virtual disk (`/dev/vda`); data directories under `/tmp` |
| JVM | OpenJDK 64-Bit Server VM 21.0.13.1 (Ubuntu build 21.0.13.1+2-1-24.04.1), mixed mode, default GC (G1) and heap. The only JVM options were the environment's: `JAVA_TOOL_OPTIONS` (trust store and proxy settings) and `_JAVA_OPTIONS=-XX:+UnlockDiagnosticVMOptions -XX:DisableIntrinsic=_base64_encodeBlock,_base64_decodeBlock` |
| Build | Gradle test JVM, JUnit 6, Ratis 3.3.1 (Netty transport) |
| Flush policy | `EVERY_APPEND` (fsync per append batch; the `LogConfig` default) |
| Cluster | 3 nodes in one JVM, loopback, session timeout 1.5 s, replica lag time 1.5 s, 1 partition, RF 3, `min.insync.replicas` 2 |
| Per seed | 5 s of faults, then heal and settle; about 7 s per seed on average |

### Results

Two runs on the final code, 320 seeds in total, **0 violations**:

| | Run A | Run B | Total |
|---|---|---|---|
| Seeds | 200 (2000 to 2199) | 120 (1000 to 1119) | 320 |
| Wall time | 1368 s | 824 s | 2192 s |
| Seeds with a violation | 0 | 0 | 0 |
| Slowest seed / slowest settle | 8.9 s / 1.6 s | 8.7 s / 1.5 s | |
| Kill follower | 100 | 67 | 167 |
| Kill leader | 120 | 58 | 178 |
| Kill controller | 42 | 37 | 79 |
| Isolate leader (Raft links) | 137 | 82 | 219 |
| Isolate a node, data path also stopped | 84 | 60 | 144 |
| Partition of one pair | 105 | 52 | 157 |
| Fetch stall | 206 | 129 | 335 |
| Slow disk | 168 | 118 | 286 |
| **Faults injected** | 962 | 603 | **1565** |
| Acknowledged `acks=all` records (all in the final log) | 75,393 | 38,011 | 113,404 |
| Acknowledged `acks=1` records | 139,959 | 80,354 | 220,313 |
| `acks=1` records missing from the final log (allowed, counted) | 8,935 | 2,698 | 11,633 (5.3%) |
| Duplicates in the final logs (retries, allowed, counted) | 314 | 143 | 457 |
| Duplicates that landed out of order (allowed, counted) | 166 | 70 | 236 |
| HW decreases of a node in one epoch across its own restart (counted) | 28 | 8 | 36 |
| Records in the final committed logs | 206,900 | 115,985 | 322,885 |
| Consumer observations checked | 965,559 | 525,038 | 1,490,597 |

Producer errors seen (retried): `NOT_ENOUGH_REPLICAS`, `NOT_LEADER`, `FENCED_LEADER_EPOCH`, `LEADER_NOT_AVAILABLE`, I/O errors and socket timeouts; no batch was abandoned. The `acks=all` rate was about 70 acknowledged records per second averaged over the fault phases; it says nothing about throughput (the workload is not a benchmark).

### Runs before the final code

These are kept because they found problems, not hidden because they were not clean:

- **Seeds 1000 to 1119, before the test harness picked ports from a fixed range**: one aborted seed (1079): a node's Ratis server could not lock its storage directory when the harness started it. This is a test-harness limitation: a Raft server whose start fails (for example on a port clash) keeps its storage lock for the life of the JVM. The harness now picks ports from 20000 to 29999 (below the ephemeral range) and never hands one port out twice. The other 119 seeds had no violation.
- **Seeds 1000 to 1119, with the port range but not yet the "never twice" rule**: one failure, seed 1020: after the fault phase one follower (node 2, restarted at the end of the phase) stayed at log end 746 and HW 676 while the leader was at 1053, outside the ISR, for the full 25 s settle deadline. Nothing was lost; the cluster did not converge. It did **not** reproduce in 3 reruns of the seed, nor in the 320 seeds of the final runs above, which include seeds 1000 to 1119 again. The cause is not known and it is not fixed. This run still had the harness bug described in the next item (a port could be handed to two listeners), which cannot be ruled out as the cause, but nothing shows that it was; the settle failure message now prints each node's fetch state and the stacks of the follower fetcher threads, so the next occurrence will be diagnosable. Treat it as an open liveness question: a restarted follower may, rarely, fail to catch up for a long time.

  **Follow-up investigation (2026-12-22).** What the saved report shows: node 2 had the current view (leader 0, epoch 2, ISR [0, 1]) and was not failed, so it had heard of the leader but fetched nothing for 25 s. It had been restarted at 5014 ms while its Raft links were still cut; they healed 30 ms later. Code paths checked and ruled out:
  - a missed metadata change: listeners are registered before the Raft server starts, and loading a snapshot also notifies them;
  - a replica restored into a role that skips the fetcher: a restarted replica starts with no role;
  - a read that blocks forever: replica clients have 3 s connect and read timeouts;
  - a loop between the leader's divergence check and the follower's reconcile: both use the same epoch lookup.

  Tests:
  - A new test, `ReplicationTest.aFollowerRestartedWhileItsRaftLinksAreCutCatchesUpAfterTheHeal`, replays the pattern (kill, ISR shrink without the follower, restart behind cut Raft links, heal after 0 to 2000 ms). It converged in 80 rounds: 70 plain restarts, plus 10 where the old data port was taken so the harness had to restart the node on new ports. A 4-round version runs in the normal build.
  - Seed 1020 itself passed 20 more reruns, 24 in total.

  Not reproduced and not explained. Leading suspect: the old harness's port handling, but no evidence ties it to this run. Still open.
- A seed (2032) in an interrupted run aborted at cluster start; that was a bug in the new port allocation of the harness (the same random port handed out twice, so the node could not bind), fixed before the final runs.

### Bugs found in the engine

Two high watermark defects found on 2026-12-25 (below). Seed 1020 above is still unexplained. The HW observation in the not-tolerated list is a behaviour, not a violation of the checked properties.

## Follow-up investigation (2026-12-25)

### The failure

In CI (GitHub Actions, `ubuntu-latest`, commit f3769da, `./gradlew build`), seed 3 failed to converge: node 1, restarted, was `failed=true` at log end 677 and HW 677 while the leader (node 0, epoch 1) was at 783. A replica fetcher had thrown and fail-stopped the replica. The exception itself was not in the CI output, so **its cause in that run is not known for certain**. The failure message now prints it (`failed=true(why=...)`).

### Reproduction attempts

No attempt reproduced the CI run. On the unfixed code: seed 3 alone 60 times, seeds 1 to 5 in one JVM 20 times, and seeds 1 upwards (cut off by a 900 s limit), several of these in parallel on 4 vCPUs; then, with a 300 ms delay injected before every ISR change is sent, seeds 1 to 60 and seed 3 40 more times. No replica stopped and no run had a violation.

### Two defects found in the code, each shown by a test

Both let a leader move its HW over records that the next leader did not have. When the old leader then follows, it is told to truncate below its HW and fail-stops, with the HW equal to its log end, as node 1 showed. The checkpoint keeps that HW, so it fails again after every restart.

1. **ISR expansion in flight.** A leader asks the controller to add a follower, and computes the HW over the old ISR until it hears the answer. If the controller has committed the change (and the reply is slow or lost), it can elect the new member, which may lack records the old leader has committed since. With an old ISR of two or more members those records could have been acknowledged to `acks=all` producers, so this could also lose acknowledged data. **Fix:** the HW also waits for proposed members until the outcome is known (see [replication.md](replication.md)). Tests: `PartitionReplicaTest.theHighWatermarkWaitsForAFollowerThatIsBeingAddedToTheIsr` and `anUnansweredIsrChangeKeepsTheHighWatermarkBackUntilALaterOneIsAnswered`.
2. **Acting on replayed metadata.** A restarted node applied every metadata change it replayed. Replaying "this node leads, ISR of one" moved its HW to its log end, over an unreplicated suffix. **Fix:** replication starts only once the node has applied its own registration. Test: `ReplicationTest.aRestartedOldLeaderDoesNotCommitItsUnreplicatedSuffixWhileReplayingOldMetadata`, which failed with `refusing to truncate rep-0 to 5, below the high watermark 10`. It deletes the Raft snapshots before the restart, as a process crash would leave none from shutdown; the in-process kill of the harness does write one, so this path is unlikely to be what happened in CI.

All three tests fail without their fix. Fail-stop itself is unchanged: in both cases the node's HW really did claim records the leader does not have, so retrying would only hide that. A replica already in this state is not repaired by the fix.

Defect 1 fits the CI state and timeline (node 1, the first replica and so presumably the first leader, lost leadership early, before it was ever killed), and is the leading candidate, but that is an inference. Neither defect explains seed 1020: there the follower was not failed, it just fetched nothing.

### Results after the fix

`./gradlew :engine:test`: 220 tests, 0 failures. `./gradlew :engine:faultSoak -Pfaults.seeds=200 -Pfaults.firstSeed=2000`, same machine type, OS, JDK and flush policy as the environment table above (4 vCPUs, Intel Xeon @ 2.30 GHz, OpenJDK 21.0.13.1):

| | |
|---|---|
| Seeds / with a violation | 200 (2000 to 2199) / 0 |
| Wall time | 1404 s (slowest seed 9.2 s, slowest settle 2.0 s) |
| Faults injected | 956 |
| Acknowledged `acks=all` records (all in the final log) | 71,408 |
| Acknowledged `acks=1` records (missing from the final log: allowed, counted) | 135,877 (7,674) |
| HW decreases of a node in one epoch across its own restart | 13 |

A clean soak does not show the CI failure is fixed: the same seeds were also clean before these changes.

## Audit fixes (2026-12-27)

An audit found two defects in failure handling. Neither was found by the fault runs, which inject slow disks but no failing ones.

1. **A failed append could leave the log unopenable.** If a batch spanned two segments and the roll failed after the first part was written, the in-memory end offset stayed old and later appends overlapped the written records. Reopening then failed with `CorruptLogException: gap in log: segment ending at offset 2 is followed by one starting at 1`. **Fix:** any failure in `Log.append` once writing may have started, or in `Log.flush`, stops the log until it is reopened (see [write-path.md](write-path.md)). Tests: `AppendFailureTest.aFailedRollInTheMiddleOfABatchStopsTheLogAndReopeningRecoversIt` and `aFailedFlushStopsTheLog`.
2. **Followers treated local disk errors as network errors.** The replica fetcher retried every `IOException`, including a failed append or fsync of its own log. **Fix:** only network errors are retried; a local IO error stops the replica (see [replication.md](replication.md)). Tests: `ReplicationTest.aFollowerWhoseLocalAppendFailsIsStoppedAndDoesNotRetry`, with the disk error injected through `Log.setAppendFailureForTesting`, and `ReplicaFetcherTest.aLeaderThatDropsEveryConnectionIsRetried`, which checks that network errors are still retried.

The three tests of the two fixes fail without them; the retry test covers existing behaviour and passes either way. Disk errors are still not part of the fault runs: these are targeted tests.

After the fixes, `./gradlew :engine:test`: 224 tests, 0 failures. `./gradlew :engine:faultSoak -Pfaults.seeds=50 -Pfaults.firstSeed=3000`, on 4 vCPUs (Intel Xeon @ 2.10 GHz, virtual machine), Ubuntu 24.04.5, Linux 6.18.44, OpenJDK 21.0.13.1, `EVERY_APPEND`, same cluster settings as above:

| | |
|---|---|
| Seeds / with a violation | 50 (3000 to 3049) / 0 |
| Wall time | 358 s (slowest seed 8.8 s, slowest settle 1.7 s) |
| Faults injected | 264 |
| Acknowledged `acks=all` records (all in the final log) | 16,663 |
| Acknowledged `acks=1` records (missing from the final log: allowed, counted) | 38,589 (5,554) |
| HW decreases of a node in one epoch across its own restart | 2 |
