# ADR-0022: Experimental replication with a Ratis controller, pull-based followers and leader epochs

## Status
Accepted (2026-12-21). Implemented in Phase 7. Experimental: this does not make the engine production-ready or Kafka-compatible.

## Context
Phase 7 adds replication to the engine: leaders and followers, leader epochs, a high watermark, fencing of stale leaders and truncation of divergent logs, with fault tests and a written list of the faults tolerated and not tolerated. The audit (docs/AUDIT.md) asks for an established consensus implementation instead of a hand-made protocol.

Today the engine is single-node:
- There is no node id, cluster, epoch or high watermark.
- `Log` has no truncate-after-offset operation.
- A produce request is acknowledged after the local append and the fsync its flush policy requires (ADR-0006).
- The wire protocol has one global version (1) and no leader or fencing errors.

## Options considered
1. Replicate every partition's data through Raft (one Raft group per partition, or one for everything)
2. A Raft-replicated controller for metadata and leadership, plus pull-based log replication with leader epochs and a high watermark (the KRaft and KIP-101 design)
3. A hand-written election and replication protocol

## Decision
Option 2.

### Controller (Apache Ratis)
- All nodes of a cluster form one Ratis (Raft) group. The group's Raft leader acts as the **controller**. Ratis 3.3.1 with the Netty transport; versions pinned in the catalog.
- The replicated state machine holds the cluster metadata: registered nodes, topics, and for each partition its replica list, leader, **leader epoch** and **in-sync replica set (ISR)**. Every change is a Raft log entry, so a change is either committed by a majority or does not happen. Commands are deterministic: no wall-clock reads inside the state machine.
- **Liveness.** Nodes send heartbeats to the controller outside the Raft log. The controller keeps their times in memory. When a node misses heartbeats for the session timeout, the controller commits leader changes for the partitions that node leads. A new controller waits one full session timeout before it acts, so it never acts on heartbeats it has not seen.
- **Partition leader election.** The new leader is the first live replica in the ISR, and the leader epoch is incremented. If no ISR member is alive, the partition has no leader and is unavailable. **Unclean election (choosing a replica outside the ISR) is not supported.**
- Cluster membership is static: node ids and addresses come from configuration. Adding or removing nodes is out of scope.

### Data replication
- **Pull-based.** A follower sends `REPLICA_FETCH` to the leader with its log end offset and the epoch of its last record. The leader returns records and its high watermark. A follower appends what it receives and records each epoch's start offset.
- **Leader epoch cache.** Each partition keeps a checkpoint file of (epoch → start offset). A leader adds an entry when it first appends in a new epoch; a follower adds one when replicated records start a new epoch. The record format is unchanged: epochs live only in this cache, as boundaries.
- **Divergence and truncation.** A node that becomes a follower first asks the leader with `OFFSET_FOR_LEADER_EPOCH` where its last epoch ends on the leader. It then truncates its log to that offset with a new `Log.truncateTo(offset)`, before it fetches anything. This removes records a deposed leader wrote but never committed.
- **High watermark (HW).** The leader tracks each follower's log end offset. HW = the minimum log end offset over the ISR. Consumers only read below the HW. The HW is checkpointed and only moves forward on the leader; a follower takes the leader's HW, capped at its own log end.
- **ISR changes go through the controller.** A follower that falls behind for longer than the replica lag time is removed from the ISR, and one that catches up is added back. Both changes are requests to the controller and take effect only once committed. This is the fencing argument: a deposed leader cut off from the majority cannot commit an ISR shrink. So it cannot advance its HW past records the real ISR has not stored, and it cannot acknowledge an `acks=all` write.
- **Acknowledgement.** `acks=all` (the default for replicated topics) completes when the HW passes the records and the ISR has at least `min.insync.replicas` members (default 2 for a replication factor of 3). Otherwise the request fails with `NOT_ENOUGH_REPLICAS`. `acks=leader` completes after the leader's local append and can lose acknowledged records on failover; it is documented as such.
- **Fencing.** Produce, fetch and replica-fetch requests carry the leader epoch the client or follower believes in. A node rejects a request with `NOT_LEADER` if it does not lead the partition, and with `FENCED_LEADER_EPOCH` if the request's epoch is older or newer than its own. Clients refresh metadata on these errors and retry.

### Protocol and compatibility
- Wire protocol version 2:
  - new APIs `REPLICA_FETCH` and `OFFSET_FOR_LEADER_EPOCH`
  - leader and epoch in metadata responses
  - epoch and acks in produce and fetch requests
  - new error codes `NOT_LEADER`, `FENCED_LEADER_EPOCH`, `NOT_ENOUGH_REPLICAS` and `LEADER_NOT_AVAILABLE`
- Version 1 is no longer accepted: the engine is experimental and has no external clients.
- **Single-node mode stays.** Without cluster configuration the engine behaves as today, and the existing tests keep passing.

### Out of scope (documented as faults not tolerated)
- Consumer offsets are not replicated in this phase; they stay in local checkpoint files (ADR-0011).
- Dynamic membership, rack awareness, unclean election, and replica reassignment.
- Byzantine faults, and disks that silently lose fsynced data.

### Fault testing
- An in-process cluster harness runs 3 nodes with fault injection:
  - **Network partitions:** a test-only link filter in the transport drops or delays traffic between chosen node pairs, for both Ratis and replication traffic.
  - **Kills:** a node is stopped abruptly, without a graceful shutdown, then restarted on the same data.
  - **Slow disks:** a test-only delay is added to append and fsync.
- A seeded random fault schedule (a "nemesis") runs while clients produce with `acks=all` and consume. A checker validates the recorded history:
  - an acknowledged `acks=all` record is never lost
  - for each partition, all nodes agree on the record at every committed offset
  - the HW never goes backwards
  - per-partition order holds
  - consumers never see an offset at or above the HW
- A failing seed reproduces the failure.
- `docs/engine/replication.md` describes the design. Its table of faults tolerated and not tolerated is the Phase 7 deliverable named in the roadmap.

## Reasons
- Raft for metadata and leadership is an established, studied design, and Ratis is a maintained Java implementation, so the hard part (election and committing metadata) is not hand-made.
- Pull replication with leader epochs (KIP-101) fixes the known failure of truncating by high watermark alone. Keeping epochs in a cache file avoids changing the record format.
- Routing ISR changes through the controller gives a short, checkable argument for why a partitioned old leader cannot acknowledge or expose uncommitted data.

## Consequences
- Large changes to the engine: cluster configuration, a controller, a replica manager, protocol version 2, and client leader discovery.
- Ratis brings its own dependencies (its shaded third-party jars) and threads. It runs only in cluster mode.
- Fault tests are slower than unit tests. A short seeded run is part of the build; long runs are a separate task.
- This is a learning implementation. Its guarantees are only what the fault tests and the faults table show.
