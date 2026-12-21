# Experimental replication (work in progress)

Status: **milestone 7.3 of Phase 7** (controller, election, and the replication data path). The nemesis (seeded fault schedule), the history checker and the final faults table are milestone 7.4. The design is ADR-0022. This engine is experimental: it is not production-ready and not Kafka-compatible.

## What exists after 7.3

- A cluster of nodes with static membership. All nodes form one Apache Ratis (3.3.1, Netty transport) Raft group. The Raft leader is the **controller**.
- A replicated state machine holds the metadata: registered nodes, topics (partition count, replication factor) and for each partition its **replicas** (ordered), **leader** (-1 = none), **leader epoch** and **ISR**.
- Failure detection by heartbeats, and leader election from the ISR.
- A `MetadataCache` on every node, filled from the node's own applied Raft log.
- **Pull replication** (this milestone): followers fetch from the leader with `REPLICA_FETCH`, leaders track follower progress, compute the **high watermark (HW)** and keep the **ISR** through the controller. `acks=all` completes when the HW passes the record. A deposed leader is fenced and its divergent suffix is truncated (KIP-101 style, with `OFFSET_FOR_LEADER_EPOCH`).

## The data path (7.3)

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

### Leader: follower progress, HW, consumers

- Each `REPLICA_FETCH` validates the follower is a replica, the offset is in `[logStart, LEO]` and the follower's last epoch ends here at or after its fetch offset; else `OFFSET_OUT_OF_RANGE`, so a diverged follower can never be counted. It then records the follower's LEO (= its fetch offset) and the time it was last "caught up" (reached the leader's LEO now, or the LEO the leader had at its previous fetch).
- **HW = min LEO over the current ISR** (the leader's own LEO included; a follower not heard from since this leader started counts as -1). It never moves backwards on a leader, is persisted by `HighWatermarkCheckpoint` (the file `replication-offset-checkpoint` in the data dir) about every 500 ms and at graceful shutdown, and is recomputed on every follower fetch, every append wait and every 100 ms.
- **Consumers** (`FETCH`) only receive records with offset below the HW; the response's `endOffset` is the HW in cluster mode. A leader's HW right after a failover can be lower than the old leader's (a follower learns the HW one fetch late); the guarantee is no loss of acknowledged records, not a monotone HW across leaders.
- A `REPLICA_FETCH` response carries at most `min(request.maxBytes, server maxFetchBytes)` of records (at least one record), so memory per request is bounded.

### ISR maintenance

Every 100 ms the leader of a partition decides:
- **Shrink:** a follower in the ISR that has not been caught up to the leader's LEO for `replicaLagTime` (default 10 s) is removed. A follower that never fetches is removed too.
- **Expand:** a replica outside the ISR whose LEO has reached the HW and which fetched within `replicaLagTime` is added.

Both are one `ChangeIsr(tp, newIsr, leaderEpoch, self)` command through the controller, one in flight per partition, on a virtual thread. The local ISR changes only after the controller accepted. If the controller answers "stale epoch" or "requester is not the leader", this node is fenced: it stops acting as leader (pending waiters fail with `FENCED_LEADER_EPOCH`) until the metadata makes it a follower. If the controller cannot be reached, the leader keeps its ISR; so a leader cut off from the controller cannot shrink its ISR, cannot advance the HW past what the real ISR stores, and cannot acknowledge `acks=all` (the argument of the ADR).

### Produce and acks

- `acks=1` (`ProduceRequest.ACKS_LEADER`) completes after the local append, as before. It can lose acknowledged records on failover, by design.
- `acks=all` (`ACKS_ALL`, -1): refused with `NOT_ENOUGH_REPLICAS` if the ISR has fewer than `minInsyncReplicas` (default 2) members before appending. After the append the request waits for the HW to reach its last offset, up to the server's request timeout (then `OVERLOADED`, retriable; the records may or may not become committed). If the ISR has shrunk below `minInsyncReplicas` by the time the HW passes, it fails with `NOT_ENOUGH_REPLICAS` (the records stay in the log, so a retry may duplicate them: there are no idempotent producers).
- A deposed leader answers `NOT_LEADER` (its metadata shows another leader) or `FENCED_LEADER_EPOCH` (the request epoch differs from the current one); its pending `acks=all` waiters fail with the same errors as soon as it learns of the change.

### Restart

On start the node loads `replication-offset-checkpoint` and, per partition, `leader-epoch-checkpoint`. A replica's HW starts as the checkpointed value capped at the log end (the log may be shorter after a crash), and epoch entries that start at or beyond the log end are dropped. It then waits for the metadata: as a follower it reconciles with the leader before fetching, as in step 1 above; as the leader of an unchanged epoch it continues at its log end with its HW. There is no separate "truncate to HW" step: the HW only bounds how far reconcile may cut.

## What is not in 7.3

- Nemesis (seeded random faults while clients produce and consume) and the history checker: 7.4. The tests below are deterministic scenarios.
- The final faults table: the draft below stays marked as such until 7.4.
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
- **Partitions.** Every Raft port is fronted by a `LinkProxy`. Nodes have one address in the Raft group, so a proxy cannot be per link; it finds the sender of each connection from the requestor id in the first Ratis frame and consults a `LinkFilter` of blocked directed links. A blocked link stalls bytes in the proxy until it heals (a stalled TCP connection, not a reset). `links().partition(a, b)` blocks both directions. The data (client) ports are not proxied. For data-path faults the harness has `pauseFetch(id, paused)`: while paused a node's follower fetchers send nothing, so it behaves as a slow or cut-off follower for every partition it follows (leader-side serving is unchanged). A fully cut-off leader is built from `links()` on the Raft links plus `pauseFetch` on the other nodes. There is no delay or reordering injection and no per-link data-port fault; 7.4 may add them. `ClusterHarness(..., replicaLag)` sets the replica lag time (tests use 1.5 s).

`ReplicationTest` (no Docker) covers: identical offsets, timestamps and CRC32C on all replicas and the epoch cache; HW gating of consumer fetch; `acks=all` with `NOT_ENOUGH_REPLICAS` and ISR below min; a pending `acks=all` not acknowledged with one copy; ISR shrink for a paused follower and expansion after it resumes; leader kill with a concurrent `acks=all` producer (no acknowledged record lost on the new leader); a divergent old leader truncating its unreplicated suffix and rejoining the ISR; stale-epoch produce to a deposed leader and failure of its pending `acks=all`; a follower restart reloading HW and epochs; unit checks of HW clamping and of the never-truncate-below-HW rule.

## Faults (draft; filled in by 7.4)

| Fault | Tolerated? | Evidence | Notes |
|---|---|---|---|
| One node killed, minority of the cluster | scenario tests pass; nemesis in 7.4 | `ClusterTest`, `ReplicationTest` (leader kill, follower kill and restart) | |
| Node partitioned from the controller | to be shown in 7.4 | `ClusterTest` | treated as dead after `sessionTimeout` |
| Controller killed | to be shown in 7.4 | `ClusterTest` | new controller waits one `sessionTimeout` |
| All ISR members of a partition killed | partition unavailable, by design | `ClusterTest` | no unclean election |
| Majority of nodes lost | not tolerated | | no controller, metadata frozen |
| Acknowledged `acks=all` record survives leader failure | one scenario passes; random schedules and checker in 7.4 | `ReplicationTest` | |
| Deposed leader with an unreplicated suffix | truncated on rejoin, scenario passes | `ReplicationTest` | KIP-101 style |
| Follower cut off or slow | leaves the ISR after `replicaLagTime`, rejoins when caught up | `ReplicationTest` (fetch pause) | data ports are not proxied |
| Committed offsets after failover | not tolerated | | local files, not replicated |
| Slow disk, clock jumps, Byzantine faults, silent disk corruption | not tested / out of scope | | |
