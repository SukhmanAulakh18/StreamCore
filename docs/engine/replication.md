# Experimental replication (work in progress)

Status: **milestone 7.2 of Phase 7** (controller, cluster configuration, leader election). Data replication, the high watermark, ISR shrinking and the fault test are milestones 7.3 and 7.4. The design is ADR-0022. This engine is experimental: it is not production-ready and not Kafka-compatible.

## What exists after 7.2

- A cluster of nodes with static membership. All nodes form one Apache Ratis (3.3.1, Netty transport) Raft group. The Raft leader is the **controller**.
- A replicated state machine holds the metadata: registered nodes, topics (partition count, replication factor) and for each partition its **replicas** (ordered), **leader** (-1 = none), **leader epoch** and **ISR**.
- Failure detection by heartbeats, and leader election from the ISR.
- A `MetadataCache` on every node, filled from the node's own applied Raft log.
- Wire behaviour in cluster mode: topics are created through the controller; metadata lists leader and epoch per partition; produce and fetch work only on the partition's leader.

**Interim until 7.3:** the leader appends to its local log and acknowledges. Nothing is copied to followers, there is no high watermark and `acks` is ignored. A leader change therefore loses the old leader's records from the clients' point of view. Do not read anything into acknowledged writes in cluster mode yet.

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
| `replicaLagTime` | 10 s | follower lag before leaving the ISR (used in 7.3) |
| `minInsyncReplicas` | 2 | smallest ISR for `acks=all` (used in 7.3) |
| `snapshotThreshold` | 1000 | Ratis snapshots the controller state every N log entries |

The Raft election timeout is derived: minimum `max(500 ms, sessionTimeout / 3)`, maximum 1.5 times that. The default replication factor of a topic created over the wire is `min(3, number of peers)`; the wire request does not carry one.

Dependencies: `ratis-server`, `ratis-netty`, `ratis-client` and, at runtime, `ratis-metrics-default` (without it the Raft server fails at startup with `ClassNotFoundException: MetricRegistriesImpl`). They add about 20 MB of jars, mostly the shaded gRPC/Netty/protobuf in `ratis-thirdparty-misc`. No `--add-opens` or other JVM flag was needed on Java 21. Ratis logs through SLF4J; without a provider it prints a warning and logs nothing.

## Controller state machine

Commands are Raft log entries in a small versioned binary form (`Command`): `RegisterNode`, `CreateTopic`, `ElectLeader`, `ChangeIsr`. They are applied in log order to an immutable `ClusterView`, by pure functions, so every node reaches the same state. No clock or randomness is read while applying. Each command returns accepted or rejected, and a rejected one changes nothing.

- **CreateTopic(name, partitions, rf):** rejected if the topic exists or `rf` is larger than the registered nodes. Replicas of partition `p` are the registered nodes, in id order, starting at `crc32c(name) mod n + p` and taking `rf` consecutive nodes (wrapping). The first replica is the leader, epoch 0, ISR = all replicas.
- **ElectLeader(tp, newLeader, expectedEpoch):** applied only if `expectedEpoch` equals the current epoch; otherwise rejected as stale. `newLeader` must be in the ISR (or -1 for no leader). The epoch grows by one. **The old leader is removed from the ISR** when a new leader is elected, as Kafka does, so a revived old leader must catch up and rejoin through `ChangeIsr` (7.3). With `newLeader = -1` the ISR is left as it was, so the partition can recover when an ISR member returns. There is no unclean election.
- **ChangeIsr(tp, newIsr, leaderEpoch, requester):** applied only if `leaderEpoch` is current, `requester` is the current leader, `newIsr` has no duplicates, contains the leader and is a subset of the replicas. Nothing issues it yet; 7.3 does.

Invariants: `ISR` is a subset of `replicas`; `leader == -1` or `leader` is in the ISR.

**Snapshots.** `takeSnapshot` writes the whole state to a file named by term and index (plus an MD5 file); Ratis calls it every `snapshotThreshold` entries and purges the log behind it. On start the state machine loads the latest snapshot and Ratis replays the entries after it. `ClusterNode.restoredSnapshotIndex()` shows what was loaded; `ClusterTest` checks that a full restart restores from snapshots.

## Heartbeats and failure detection

Every node sends a heartbeat to the current Raft leader every `heartbeatInterval`, using a Ratis **read-only query** (`sendReadOnly`). A query is answered by `StateMachine.query` on the leader and is never appended to the Raft log. That is the point: heartbeats are frequent and carry no state worth replicating, and a log entry per node per second would grow the log and cost an fsync on a majority each time. The controller keeps the last heartbeat time of each node in memory only. A node that is not the Raft leader cannot answer the query, so Ratis redirects the client to the leader and a heartbeat reaches the controller or nowhere.

The controller (only while it is a ready Raft leader) ticks every few hundred milliseconds. A node is live if it was heard within `sessionTimeout`; the controller is always live to itself. For each partition whose leader is dead, it commits `ElectLeader` with the first live ISR member in replica order, or -1 if there is none. For a leaderless partition with a live ISR member it elects that member. The command carries the epoch the controller saw, so a stale decision is rejected by the state machine.

**New controller grace period.** The first time a node sees itself as ready Raft leader in a term, it records the time and does nothing until one full `sessionTimeout` has passed, so it only acts on heartbeats it had a chance to receive.

**Registration.** A node registers itself with `RegisterNode` (retried until accepted) before its heartbeats matter; topics are assigned only to registered nodes.

## Node side

- `ControllerClient`: two Ratis clients, one for commands (retries for several seconds, then fails with `IOException`) and one for heartbeats (short timeout, never queues up).
- `MetadataCache`: the node is itself a Raft peer, so it applies the log locally; after each applied command the state machine replaces the cache's immutable `ClusterView`. A cache can lag the controller, and a node cut off from the leader stops updating. `addListener(PartitionListener)` gives `onPartitionChange(tp, leader, epoch, isr)` for every new or changed partition; it runs on the apply thread, so it must not block on Raft. 7.3 uses it.
- A node keeps local logs only for partitions it replicates: when a listener sees a topic with a partition this node replicates, the node creates the topic's local logs for exactly those partitions (`Broker.createTopic(name, partitions, localPartitions)`; the choice is stored in `topic.properties` as `local=`).

## Wire behaviour in cluster mode

- `CREATE_TOPIC` goes through the controller. `TOPIC_EXISTS` and `INVALID_PARTITION` map as before.
- `METADATA` comes from the node's cache: leader id and epoch per partition. The wire has no per-partition error, so a topic with any leaderless partition reports `LEADER_NOT_AVAILABLE` on the topic, with leader id -1 on the partitions concerned.
- `PRODUCE` and `FETCH`: `UNKNOWN_TOPIC` if the topic is not in the cache, `LEADER_NOT_AVAILABLE` if the partition has no leader, `NOT_LEADER` if this node is not the leader, `FENCED_LEADER_EPOCH` if the request carries an epoch (>= 0) other than the current one. -1 means unknown and is accepted. Partition -1 on produce picks a partition this node leads (`NOT_LEADER` if it leads none).
- Right after a topic is created a replica may still be creating its local logs for a few milliseconds; clients retry.
- Consumer offsets stay in local checkpoint files (ADR-0011) and are not replicated.

## Test harness (test sources)

`ClusterHarness` starts N nodes in one JVM on ephemeral ports with temp dirs, with `kill(id)`, `restart(id)`, `awaitLeader(tp)`, `awaitPartition(tp, predicate)` and `controllerId()`.

- **Kill** closes the node's Ratis server, client sockets, listener and broker without a graceful leave or connection draining. It is in-process: threads and file descriptors go away, but there is no lost page cache and no half-finished fsync, so it is weaker than a process crash.
- **Partitions.** Every Raft port is fronted by a `LinkProxy`. Nodes have one address in the Raft group, so a proxy cannot be per link; it finds the sender of each connection from the requestor id in the first Ratis frame and consults a `LinkFilter` of blocked directed links. A blocked link stalls bytes in the proxy until it heals (a stalled TCP connection, not a reset). `links().partition(a, b)` blocks both directions. The data (client) ports are not proxied yet; 7.3 puts replica fetch traffic through the same class. There is no delay or reordering injection yet.

## Faults (draft; filled in by 7.4)

| Fault | Tolerated? | Evidence | Notes |
|---|---|---|---|
| One node killed, minority of the cluster | to be shown in 7.4 | `ClusterTest` (controller and leader kills) | metadata only in 7.2 |
| Node partitioned from the controller | to be shown in 7.4 | `ClusterTest` | treated as dead after `sessionTimeout` |
| Controller killed | to be shown in 7.4 | `ClusterTest` | new controller waits one `sessionTimeout` |
| All ISR members of a partition killed | partition unavailable, by design | `ClusterTest` | no unclean election |
| Majority of nodes lost | not tolerated | | no controller, metadata frozen |
| Acknowledged `acks=all` record survives leader failure | not implemented | | 7.3 and 7.4 |
| Committed offsets after failover | not tolerated | | local files, not replicated |
| Slow disk, clock jumps, Byzantine faults, silent disk corruption | not tested / out of scope | | |
