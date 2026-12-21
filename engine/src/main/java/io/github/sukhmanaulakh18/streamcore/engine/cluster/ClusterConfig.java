package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Static cluster membership and timing of one node. Absence of a {@code ClusterConfig} means single-node mode.
 *
 * @param nodeId              this node's id, {@code >= 0}; must be one of {@code peers}
 * @param peers               every node of the cluster, this one included
 * @param raftStorageDir      where Ratis keeps its log and snapshots
 * @param sessionTimeout      a node whose heartbeats stop for this long is treated as dead
 * @param heartbeatInterval   how often a node heartbeats to the controller; must be well below the timeout
 * @param replicaLagTime      a follower behind for this long leaves the ISR (used from milestone 7.3)
 * @param minInsyncReplicas   smallest ISR that still accepts {@code acks=all} (used from milestone 7.3)
 * @param snapshotThreshold   Ratis takes a snapshot of the controller state every this many log entries
 */
public record ClusterConfig(
        int nodeId,
        List<Peer> peers,
        Path raftStorageDir,
        Duration sessionTimeout,
        Duration heartbeatInterval,
        Duration replicaLagTime,
        int minInsyncReplicas,
        int snapshotThreshold) {

    /**
     * One cluster member. {@code raftPort} is the address other nodes use to reach this node's Raft server;
     * {@code raftBindPort} is where it actually listens (0 = same as {@code raftPort}). They differ only when a
     * test puts a proxy in front of the node.
     */
    public record Peer(int id, String host, int raftPort, int dataPort, int raftBindPort) {
        public Peer(int id, String host, int raftPort, int dataPort) {
            this(id, host, raftPort, dataPort, 0);
        }

        public Peer {
            if (id < 0) throw new IllegalArgumentException("node id must be >= 0");
            if (host == null || host.isBlank()) throw new IllegalArgumentException("host is required");
        }

        public int effectiveRaftBindPort() {
            return raftBindPort == 0 ? raftPort : raftBindPort;
        }
    }

    public ClusterConfig {
        if (nodeId < 0) throw new IllegalArgumentException("nodeId must be >= 0");
        if (peers == null || peers.isEmpty()) throw new IllegalArgumentException("peers are required");
        peers = List.copyOf(peers);
        Set<Integer> ids = new HashSet<>();
        for (Peer p : peers) {
            if (!ids.add(p.id())) throw new IllegalArgumentException("duplicate node id " + p.id());
        }
        if (!ids.contains(nodeId)) throw new IllegalArgumentException("nodeId " + nodeId + " is not in peers");
        if (raftStorageDir == null) throw new IllegalArgumentException("raftStorageDir is required");
        if (sessionTimeout == null || sessionTimeout.isNegative() || sessionTimeout.isZero()) {
            throw new IllegalArgumentException("sessionTimeout must be positive");
        }
        if (heartbeatInterval == null || heartbeatInterval.isNegative() || heartbeatInterval.isZero()
                || heartbeatInterval.compareTo(sessionTimeout) >= 0) {
            throw new IllegalArgumentException("heartbeatInterval must be positive and below sessionTimeout");
        }
        if (replicaLagTime == null || replicaLagTime.isNegative() || replicaLagTime.isZero()) {
            throw new IllegalArgumentException("replicaLagTime must be positive");
        }
        if (minInsyncReplicas < 1) throw new IllegalArgumentException("minInsyncReplicas must be >= 1");
        if (snapshotThreshold < 1) throw new IllegalArgumentException("snapshotThreshold must be >= 1");
    }

    public static ClusterConfig of(int nodeId, List<Peer> peers, Path raftStorageDir) {
        return new ClusterConfig(nodeId, peers, raftStorageDir, Duration.ofSeconds(6), Duration.ofSeconds(1),
                Duration.ofSeconds(10), 2, 1000);
    }

    public ClusterConfig withSessionTimeout(Duration v) {
        return new ClusterConfig(nodeId, peers, raftStorageDir, v, heartbeatInterval, replicaLagTime,
                minInsyncReplicas, snapshotThreshold);
    }

    public ClusterConfig withHeartbeatInterval(Duration v) {
        return new ClusterConfig(nodeId, peers, raftStorageDir, sessionTimeout, v, replicaLagTime,
                minInsyncReplicas, snapshotThreshold);
    }

    public ClusterConfig withSnapshotThreshold(int v) {
        return new ClusterConfig(nodeId, peers, raftStorageDir, sessionTimeout, heartbeatInterval, replicaLagTime,
                minInsyncReplicas, v);
    }

    public Peer self() {
        return peer(nodeId);
    }

    public Peer peer(int id) {
        for (Peer p : peers) if (p.id() == id) return p;
        throw new IllegalArgumentException("unknown node " + id);
    }

    /** Parses {@code 0=host:raftPort:dataPort,1=host:raftPort:dataPort,...}. */
    public static List<Peer> parsePeers(String spec) {
        List<Peer> out = new ArrayList<>();
        for (String item : spec.split(",")) {
            String[] kv = item.trim().split("=", 2);
            if (kv.length != 2) throw new IllegalArgumentException("bad peer '" + item + "', expected id=host:raft:data");
            String[] hp = kv[1].split(":");
            if (hp.length != 3) throw new IllegalArgumentException("bad peer '" + item + "', expected id=host:raft:data");
            try {
                out.add(new Peer(Integer.parseInt(kv[0].trim()), hp[0], Integer.parseInt(hp[1]), Integer.parseInt(hp[2])));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("bad number in peer '" + item + "'", e);
            }
        }
        return out;
    }
}
