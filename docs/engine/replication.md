# Experimental replication

Status: **Phase 7 complete** (controller, election, replication data path, randomized fault tests). The faults tolerated and not tolerated, with the evidence and the soak environment, are in [faults.md](faults.md). The design is ADR-0022. This engine is experimental: it is not production-ready and not Kafka-compatible.

## What exists

- A cluster of nodes with static membership. All nodes form one Apache Ratis (3.3.1, Netty transport) Raft group. The Raft leader is the **controller**.
- A replicated state machine holds the metadata: registered nodes, topics (partition count, replication factor) and for each partition its **replicas** (ordered), **leader** (-1 = none), **leader epoch** and **ISR**.
- Failure detection by heartbeats, and leader election from the ISR.
- A `MetadataCache` on every node, filled from the node's own applied Raft log.
- **Pull replication** (this milestone): followers fetch from the leader with `REPLICA_FETCH`, leaders track follower progress, compute the **high watermark (HW)** and keep the **ISR** through the controller. `acks=all` completes when the HW passes the record. A deposed leader is fenced and its divergent suffix is truncated (KIP-101 style, with `OFFSET_FOR_LEADER_EPOCH`).

## The data path

Code: `cluster/ReplicaManager` (per node), `cluster/PartitionReplica` (state of one partition), `cluster/ReplicaFetcher` (one platform thread per followed partition). They react to `MetadataCache.onPartitionChange`.

**Threads.** Fetchers (and the thread that submits an ISR change) are platform daemon threads, not virtual threads. The client's blocking read runs inside a `synchronized` method, and on JDK 21 a monitor pins a virtual thread to its carrier. With as many pinned fetchers as carriers (one per CPU) the server's own virtual connection threads could not run, so nothing answered the fetches and the Raft proxy traffic in the test harness stalled too; the first run of 7.3 showed exactly this as endless Raft elections. A deviation from the ADR sketch ("virtual thread per partition"), found by a thread dump and kept for that reason.

### Roles and epochs

- **Becoming leader** (`leader == self`, new epoch): persist `(epoch -> current log end offset)` in the partition's `leader-epoch-checkpoint`, only then start accepting writes. Until then produce and fetch fail with `LEADER_NOT_AVAILABLE` (retriable), so no record can land before its epoch is recorded. The node's own progress and its followers' are reset; each follower gets one replica lag time of grace.
- **Becoming follower** (new leader or new epoch): fail pending `acks=all` waiters with `NOT_LEADER`, then start a fetcher for (leader, epoch). Leader id -1 stops everything for the partition.
- Epochs only move forward; an older notification is ignored.

### Follower fetcher and divergence

1. **Reconcile first.** If the log is not empty, ask the leader `OFFSET_FOR_LEADER_EPOCH(lastEpoch)`. The answer is the largest leader epoch `<=` the requested one and where it ended. Truncate to `min(log end, answer)` with `Log.truncateTo` and `LeaderEpochCache.truncateFromEnd`, and repeat while the leader answered for an older epoch than asked. If the leader knows nothing that old, or the log has records but no epochs, truncate to the local HW (the only part known to be committed).
2. **Never below the HW.** The truncate target is checked against the local HW. A target below it is a violated invariant: the partition's replica stops (fail-stop, logged, `failed(tp)` is true) instead of cutting committed data.
3. **Fetch loop.** `REPLICA_FETCH(replicaId, fetchOffset = log end, lastFetchedEpoch, leaderEpoch, maxBytes <= 1 MiB)`. The response is applied under the replica's lock only if the role and generation are unchanged and the log end is still the offset asked for: records are appended with their offsets and timestamps (the offset must be the next one, else the response is rejected), epoch boundaries are recorded, and the HW becomes `min(leader HW, own log end)` (never decreasing). An empty answer sleeps 20 ms (there is no long poll yet, so this is the latency floor of `acks=all`).
4. **Back to reconcile** on `OFFSET_OUT_OF_RANGE` (the leader found the offset out of range or the follower's last epoch not matching its log), `FENCED_LEADER_EPOCH`, or a response that no longer applies. Other errors and I/O errors back off 100 ms and retry. The fetcher thread is never interrupted (an interrupt would close a log's file channel); it stops by a flag and by closing its socket.

**Local disk errors.** A follower retries only network errors (connect, send, receive). An IO error from applying fetched records to its own log, its epoch checkpoint or a truncate stops the replica at the first occurrence (fail-stop, logged at ERROR, `failureReason(tp)` names the error), as the leader does after a failed fsync. A stopped follower sends no more fetches, so the leader drops it from the ISR after the lag limit. A log that failed an append or flush stays unusable until the node restarts and recovers it (see [write-path.md](write-path.md)), even if the node is elected leader meanwhile.

### Leader: follower progress, HW, consumers

- Each `REPLICA_FETCH` validates the follower is a replica, the offset is in `[logStart, LEO]` and the follower's last epoch ends here at or after its fetch offset; else `OFFSET_OUT_OF_RANGE`, so a diverged follower can never be counted. It then records the follower's LEO (= its fetch offset) and the time it was last "caught up" (reached the leader's LEO now, or the LEO the leader had at its previous fetch).
- **HW = min LEO over the current ISR** (the leader's own LEO included; a follower not heard from since this leader started counts as -1). It never moves backwards on a leader, is persisted by `HighWatermarkCheckpoint` (the file `replication-offset-checkpoint` in the data dir) about every 500 ms and at graceful shutdown, and is recomputed on every follower fetch, every append wait and every 100 ms.
- **Consumers** (`FETCH`) only receive records with offset below the HW; the response's `endOffset` is the HW in cluster mode. A leader's HW right after a failover can be lower than the old leader's (a follower learns the HW one fetch late); the guarantee is no loss of acknowledged records, not a monotone HW across leaders.
- A `REPLICA_FETCH` response carries at most `min(request.maxBytes, server maxFetchBytes)` of records (at least one record), so memory per request is bounded.

### ISR maintenance

Every 100 ms the leader of a partition decides:
- **Shrink:** a follower in the ISR that has not been caught up to the leader's LEO for `replicaLagTime` (default 10 s) is removed. A follower that never fetches is removed too.
- **Expand:** a replica outside the ISR whose LEO has reached the HW and which fetched within `replicaLagTime` is added.

Both are one `ChangeIsr(tp, newIsr, leaderEpoch, self)` command through the controller, one in flight per partition, on a virtual thread. The local ISR changes only after the controller accepted. The HW is stricter: from the moment a change is proposed until the leader knows its outcome, it is the minimum over the current ISR **and** the proposed members, because the controller may have committed the change, and so may elect a new member, before the leader hears of it (Kafka's "maximal ISR"). After an unanswered proposal the leader keeps those members and proposes again, even an unchanged ISR, until one proposal is accepted. A member that stops fetching therefore holds the HW back until that answer arrives. If the controller answers "stale epoch" or "requester is not the leader", this node is fenced: it stops acting as leader (pending waiters fail with `FENCED_LEADER_EPOCH`) until the metadata makes it a follower. If the controller cannot be reached, the leader keeps its ISR (and the unresolved members above); so a leader cut off from the controller cannot shrink its ISR, cannot advance the HW past what the real ISR stores, and cannot acknowledge `acks=all` (the argument of the ADR).

### Produce and acks

- `acks=1` (`ProduceRequest.ACKS_LEADER`) completes after the local append, as before. It can lose acknowledged records on failover, by design.
- `acks=all` (`ACKS_ALL`, -1): refused with `NOT_ENOUGH_REPLICAS` if the ISR has fewer than `minInsyncReplicas` (default 2) members before appending. After the append the request waits for the HW to reach its last offset, up to the server's request timeout (then `OVERLOADED`, retriable; the records may or may not become committed). If the ISR has shrunk below `minInsyncReplicas` by the time the HW passes, it fails with `NOT_ENOUGH_REPLICAS` (the records stay in the log, so a retry may duplicate them: there are no idempotent producers).
- A deposed leader answers `NOT_LEADER` (its metadata shows another leader) or `FENCED_LEADER_EPOCH` (the request epoch differs from the current one); its pending `acks=all` waiters fail with the same errors as soon as it learns of the change.

### Restart

On start the node loads `replication-offset-checkpoint` and, per partition, `leader-epoch-checkpoint`. A replica's HW starts as the checkpointed value capped at the log end (the log may be shorter after a crash), and epoch entries that start at or beyond the log end are dropped. It then waits for the metadata, and **acts on none of it until the node has applied its own registration** (so everything committed before this start). Until then the replay of the metadata log shows old states, and a node that acted on an old one (itself leading with an ISR of one) would move its HW over records that were never replicated, then fail-stop when told to truncate them. A node that cannot reach the controller therefore does not replicate after a restart. Once caught up: as a follower it reconciles with the leader before fetching, as in step 1 above; as the leader of an unchanged epoch it continues at its log end with its HW. There is no separate "truncate to HW" step: the HW only bounds how far reconcile may cut.

## Not built, and known gaps

- Fault coverage is in [faults.md](faults.md): the seeded nemesis and history checker (`FaultTest`, `HistoryChecker`) and the list of what is not tolerated. The scenario tests listed below are deterministic.
- Leader-side long polling, replication quotas, and fetch from followers.
- Interaction of retention with replication: a follower whose fetch offset is below the leader's log start offset keeps retrying (`OFFSET_OUT_OF_RANGE`) and does not recover on its own.
- Committed consumer offsets are still local files (ADR-0011), not replicated.
- Idempotent producers: an `acks=all` retry can duplicate records.
- A killed node is an in-process stop: no lost page cache. fsync policy and its interaction with a real crash are not tested here (see ADR-0006).

## Configuration

Single-node mode (no cluster flags) is unchanged.

```
ServerMain --data-dir <dir> --node-id <n> --peers 0=host:raftPort:dataPort,1=host:raftPort:dataPort,... \
           [--raft-dir <dir>] [--session-timeout-ms <ms>]
```

`--node-id` and `--peers` go together. The node serves clients on its own peer entry's `dataPort` (`--host` and `--port` are ignored in cluster mode) and Raft on its `raftPort`. `--raft-dir` defaults to `<data-dir>/raft`.

`ClusterConfig`:

| Field | Default | Meaning |
|---|---|---|
| `nodeId` | required | this node, `>= 0`, one of the peers |
| `peers` | required | id, host, raftPort, dataPort of every node (this one included) |
| `raftStorageDir` | required | Ratis log and snapshots |
| `sessionTimeout` | 6 s | no heartbeat for this long means the node is dead |
| `heartbeatInterval` | 1 s | how often a node heartbeats; must be below `sessionTimeout` |
| `replicaLagTime` | 10 s | follower lag before leaving the ISR |
| `minInsyncReplicas` | 2 | smallest ISR for `acks=all` |
| `snapshotThreshold` | 1000 | Ratis snapshots the controller state every N log entries |

The Raft election timeout is derived: minimum `max(500 ms, sessionTimeout / 3)`, maximum 1.5 times that. The default replication factor of a topic created over the wire is `min(3, number of peers)`; the wire request does not carry one.

Dependencies: `ratis-server`, `ratis-netty`, `ratis-client` and, at runtime, `ratis-metrics-default` (without it the Raft server fails at startup with `ClassNotFoundException: MetricRegistriesImpl`). They add about 20 MB of jars, mostly the shaded gRPC/Netty/protobuf in `ratis-thirdparty-misc`. No `--add-opens` or other JVM flag was needed on Java 21. Ratis logs through SLF4J; without a provider it prints a warning and logs nothing.

## Controller state machine

Commands are Raft log entries in a small versioned binary form (`Command`): `RegisterNode`, `CreateTopic`, `ElectLeader`, `ChangeIsr`. They are applied in log order to an immutable `ClusterView`, by pure functions, so every node reaches the same state. No clock or randomness is read while applying. Each command returns accepted or rejected, and a rejected one changes nothing.

- **CreateTopic(name, partitions, rf):** rejected if the topic exists or `rf` is larger than the registered nodes. Replicas of partition `p` are the registered nodes, in id order, starting at `crc32c(name) mod n + p` and taking `rf` consecutive nodes (wrapping). The first replica is the leader, epoch 0, ISR = all replicas.
- **ElectLeader(tp, newLeader, expectedEpoch):** applied only if `expectedEpoch` equals the current epoch; otherwise rejected as stale. `newLeader` must be in the ISR (or -1 for no leader). The epoch grows by one. **The old leader is removed from the ISR** when a new leader is elected, as Kafka does, so a revived old leader must catch up and rejoin through `ChangeIsr`. With `newLeader = -1` the ISR is left as it was, so the partition can recover when an ISR member returns. There is no unclean election.
- **ChangeIsr(tp, newIsr, leaderEpoch, requester):** applied only if `leaderEpoch` is current, `requester` is the current leader, `newIsr` has no duplicates, contains the leader and is a subset of the replicas. The leader of the partition issues it (see ISR maintenance).

Invariants: `ISR` is a subset of `replicas`; `leader == -1` or `leader` is in the ISR.

**Snapshots.** `takeSnapshot` writes the whole state to a file named by term and index (plus an MD5 file); Ratis calls it every `snapshotThreshold` entries and purges the log behind it. On start the state machine loads the latest snapshot and Ratis replays the entries after it. `ClusterNode.restoredSnapshotIndex()` shows what was loaded; `ClusterTest` checks that a full restart restores from snapshots.

## Heartbeats and failure detection

Every node sends a heartbeat to the current Raft leader every `heartbeatInterval`, using a Ratis **read-only query** (`sendReadOnly`). A query is answered by `StateMachine.query` on the leader and is never appended to the Raft log. That is the point: heartbeats are frequent and carry no state worth replicating, and a log entry per node per second would grow the log and cost an fsync on a majority each time. The controller keeps the last heartbeat time of each node in memory only. A node that is not the Raft leader cannot answer the query, so Ratis redirects the client to the leader and a heartbeat reaches the controller or nowhere.

The controller (only while it is a ready Raft leader) ticks every few hundred milliseconds. A node is live if it was heard within `sessionTimeout`; the controller is always live to itself. For each partition whose leader is dead, it commits `ElectLeader` with the first live ISR member in replica order, or -1 if there is none. For a leaderless partition with a live ISR member it elects that member. The command carries the epoch the controller saw, so a stale decision is rejected by the state machine.

**New controller grace period.** The first time a node sees itself as ready Raft leader in a term, it records the time and does nothing until one full `sessionTimeout` has passed, so it only acts on heartbeats it had a chance to receive.

**Registration.** A node registers itself with `RegisterNode` (retried until accepted) before its heartbeats matter; topics are assigned only to registered nodes.

## Node side

- `ControllerClient`: two Ratis clients, one for commands (retries for several seconds, then fails with `IOException`) and one for heartbeats (short timeout, never queues up).
- `MetadataCache`: the node is itself a Raft peer, so it applies the log locally; after each applied command the state machine replaces the cache's immutable `ClusterView`. A cache can lag the controller, and a node cut off from the leader stops updating. `addListener(PartitionListener)` gives `onPartitionChange(tp, leader, epoch, isr)` for every new or changed partition; it runs on the apply thread, so it must not block on Raft. `ReplicaManager` uses it.
- A node keeps local logs only for partitions it replicates: when a listener sees a topic with a partition this node replicates, the node creates the topic's local logs for exactly those partitions (`Broker.createTopic(name, partitions, localPartitions)`; the choice is stored in `topic.properties` as `local=`).

## Wire behaviour in cluster mode

- `CREATE_TOPIC` goes through the controller. `TOPIC_EXISTS` and `INVALID_PARTITION` map as before.
- `METADATA` comes from the node's cache: leader id and epoch per partition. The wire has no per-partition error, so a topic with any leaderless partition reports `LEADER_NOT_AVAILABLE` on the topic, with leader id -1 on the partitions concerned.
- `PRODUCE`, `FETCH`, `REPLICA_FETCH` and `OFFSET_FOR_LEADER_EPOCH`: `UNKNOWN_TOPIC` if the topic is not in the cache, `LEADER_NOT_AVAILABLE` if the partition has no leader, `NOT_LEADER` if this node is not the leader, `FENCED_LEADER_EPOCH` if the request carries an epoch (>= 0) other than the current one. -1 means unknown and is accepted. A leader that has not yet recorded its epoch answers `LEADER_NOT_AVAILABLE`. Partition -1 on produce picks a partition this node leads (`NOT_LEADER` if it leads none).
- Right after a topic is created a replica may still be creating its local logs for a few milliseconds; clients retry.
- Consumer offsets stay in local checkpoint files (ADR-0011) and are not replicated.

## Test harness (test sources)

`ClusterHarness` starts N nodes in one JVM on ephemeral ports with temp dirs, with `kill(id)`, `restart(id)`, `awaitLeader(tp)`, `awaitPartition(tp, predicate)` and `controllerId()`.

- **Kill** closes the node's Ratis server, client sockets, listener and broker without a graceful leave or connection draining. It is in-process: threads and file descriptors go away, but there is no lost page cache and no half-finished fsync, so it is weaker than a process crash.
- **Partitions.** Every Raft port is fronted by a `LinkProxy`. Nodes have one address in the Raft group, so a proxy cannot be per link; it finds the sender of each connection from the requestor id in the first Ratis frame and consults a `LinkFilter` of blocked directed links. A blocked link stalls bytes in the proxy until it heals (a stalled TCP connection, not a reset). `links().partition(a, b)` blocks both directions. The data (client) ports are not proxied. For data-path faults the harness has `pauseFetch(id, paused)`: while paused a node's follower fetchers send nothing, so it behaves as a slow or cut-off follower for every partition it follows (leader-side serving is unchanged). A fully cut-off leader is built from `links()` on the Raft links plus `pauseFetch` on the other nodes. There is no delay or reordering injection and no per-link data-port fault. A slow disk is `Log.setAppendDelayForTesting` (a sleep inside the append lock; zero and unused outside tests). `Nemesis` schedules all of these from a seed; `FaultRun` runs one seed; `HistoryChecker` checks the recorded history offline. `ClusterHarness(..., replicaLag)` sets the replica lag time (tests use 1.5 s).

`ReplicationTest` (no Docker) covers: identical offsets, timestamps and CRC32C on all replicas and the epoch cache; HW gating of consumer fetch; `acks=all` with `NOT_ENOUGH_REPLICAS` and ISR below min; a pending `acks=all` not acknowledged with one copy; ISR shrink for a paused follower and expansion after it resumes; leader kill with a concurrent `acks=all` producer (no acknowledged record lost on the new leader); a divergent old leader truncating its unreplicated suffix and rejoining the ISR; stale-epoch produce to a deposed leader and failure of its pending `acks=all`; a follower restart reloading HW and epochs; unit checks of HW clamping and of the never-truncate-below-HW rule.

## Faults

The table of faults tolerated and not tolerated, the soak results and their environment are in [faults.md](faults.md). Summary: a minority of nodes can be killed, partitioned or slowed with no acknowledged `acks=all` record lost and all replicas identical after healing, in the runs documented there; majority loss, unclean election, real crashes with lost page cache, data-port network faults, clock faults and disk corruption beyond CRC detection are not tolerated or not tested.
