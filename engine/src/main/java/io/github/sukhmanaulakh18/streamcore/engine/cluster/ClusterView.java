package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Partitioner;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Immutable controller metadata: registered nodes, topics, and per partition the replicas, leader, leader
 * epoch and ISR. All "state transitions" are pure functions of the old view and a {@link Command}, so every
 * Raft peer that applies the same log reaches the same view. No clock, no randomness.
 */
public final class ClusterView {
    public static final ClusterView EMPTY = new ClusterView(List.of(), Map.of());
    private static final int SNAPSHOT_VERSION = 1;

    /** {@code leader == -1} means no leader. Invariant: {@code leader == -1 || isr.contains(leader)}; {@code isr} is a subset of {@code replicas}. */
    public record PartitionInfo(List<Integer> replicas, int leader, int leaderEpoch, List<Integer> isr) {
        public PartitionInfo {
            replicas = List.copyOf(replicas);
            isr = List.copyOf(isr);
        }
    }

    public record TopicInfo(String name, int replicationFactor, List<PartitionInfo> partitions) {
        public TopicInfo {
            partitions = List.copyOf(partitions);
        }
    }

    /** Outcome of applying a command. */
    public record Applied(ClusterView view, boolean accepted, String reason) {}

    private final List<Integer> nodes; // sorted
    private final Map<String, TopicInfo> topics; // sorted by name

    private ClusterView(List<Integer> nodes, Map<String, TopicInfo> topics) {
        this.nodes = List.copyOf(nodes);
        this.topics = java.util.Collections.unmodifiableMap(new TreeMap<>(topics));
    }

    public List<Integer> nodes() {
        return nodes;
    }

    public Map<String, TopicInfo> topics() {
        return topics;
    }

    public PartitionInfo partition(String topic, int partition) {
        TopicInfo t = topics.get(topic);
        if (t == null || partition < 0 || partition >= t.partitions().size()) return null;
        return t.partitions().get(partition);
    }

    // ---- transitions ----

    public Applied apply(Command c) {
        return switch (c) {
            case Command.RegisterNode r -> registerNode(r);
            case Command.CreateTopic t -> createTopic(t);
            case Command.ElectLeader e -> electLeader(e);
            case Command.ChangeIsr i -> changeIsr(i);
        };
    }

    private Applied reject(String why) {
        return new Applied(this, false, why);
    }

    private Applied registerNode(Command.RegisterNode r) {
        if (r.node() < 0) return reject("invalid node id");
        if (nodes.contains(r.node())) return new Applied(this, true, "already registered");
        TreeSet<Integer> n = new TreeSet<>(nodes);
        n.add(r.node());
        return new Applied(new ClusterView(new ArrayList<>(n), topics), true, "");
    }

    private Applied createTopic(Command.CreateTopic t) {
        if (topics.containsKey(t.name())) return reject("topic exists");
        if (t.partitions() < 1) return reject("partitions must be >= 1");
        if (t.replicationFactor() < 1) return reject("replication factor must be >= 1");
        if (t.replicationFactor() > nodes.size()) {
            return reject("replication factor " + t.replicationFactor() + " exceeds registered nodes " + nodes.size());
        }
        int n = nodes.size();
        int offset = Partitioner.forKey(t.name().getBytes(StandardCharsets.UTF_8), n);
        List<PartitionInfo> parts = new ArrayList<>(t.partitions());
        for (int p = 0; p < t.partitions(); p++) {
            List<Integer> replicas = new ArrayList<>(t.replicationFactor());
            for (int j = 0; j < t.replicationFactor(); j++) replicas.add(nodes.get((offset + p + j) % n));
            parts.add(new PartitionInfo(replicas, replicas.get(0), 0, replicas));
        }
        TreeMap<String, TopicInfo> m = new TreeMap<>(topics);
        m.put(t.name(), new TopicInfo(t.name(), t.replicationFactor(), parts));
        return new Applied(new ClusterView(nodes, m), true, "");
    }

    /**
     * Epoch must match. A new leader must be in the ISR; the old leader is dropped from the ISR (as Kafka does
     * on election), so a revived old leader must catch up and rejoin through ChangeIsr. With no new leader
     * (-1) the ISR is kept, so the partition can recover when an ISR member returns.
     */
    private Applied electLeader(Command.ElectLeader e) {
        PartitionInfo cur = partition(e.topic(), e.partition());
        if (cur == null) return reject("unknown partition");
        if (e.expectedEpoch() != cur.leaderEpoch()) {
            return reject("stale epoch " + e.expectedEpoch() + ", current " + cur.leaderEpoch());
        }
        List<Integer> isr = cur.isr();
        if (e.newLeader() >= 0) {
            if (!isr.contains(e.newLeader())) return reject("new leader " + e.newLeader() + " is not in the ISR");
            if (e.newLeader() == cur.leader()) return reject("already the leader");
            List<Integer> next = new ArrayList<>(isr);
            next.remove(Integer.valueOf(cur.leader()));
            isr = next;
        } else if (e.newLeader() != -1) {
            return reject("invalid leader");
        } else if (cur.leader() == -1) {
            return reject("already without leader");
        }
        return replace(e.topic(), e.partition(), new PartitionInfo(cur.replicas(), e.newLeader(), cur.leaderEpoch() + 1, isr));
    }

    private Applied changeIsr(Command.ChangeIsr c) {
        PartitionInfo cur = partition(c.topic(), c.partition());
        if (cur == null) return reject("unknown partition");
        if (c.leaderEpoch() != cur.leaderEpoch()) return reject("stale epoch " + c.leaderEpoch() + ", current " + cur.leaderEpoch());
        if (cur.leader() < 0 || c.requester() != cur.leader()) return reject("requester is not the leader");
        List<Integer> isr = c.newIsr();
        if (isr.isEmpty() || !isr.contains(cur.leader())) return reject("ISR must contain the leader");
        if (new TreeSet<>(isr).size() != isr.size()) return reject("duplicate ISR members");
        if (!cur.replicas().containsAll(isr)) return reject("ISR must be a subset of the replicas");
        return replace(c.topic(), c.partition(), new PartitionInfo(cur.replicas(), cur.leader(), cur.leaderEpoch(), isr));
    }

    private Applied replace(String topic, int partition, PartitionInfo info) {
        TopicInfo t = topics.get(topic);
        List<PartitionInfo> parts = new ArrayList<>(t.partitions());
        parts.set(partition, info);
        TreeMap<String, TopicInfo> m = new TreeMap<>(topics);
        m.put(topic, new TopicInfo(topic, t.replicationFactor(), parts));
        return new Applied(new ClusterView(nodes, m), true, "");
    }

    // ---- snapshot codec ----

    public byte[] toSnapshot() {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bos);
            out.writeInt(SNAPSHOT_VERSION);
            out.writeInt(nodes.size());
            for (int n : nodes) out.writeInt(n);
            out.writeInt(topics.size());
            for (TopicInfo t : topics.values()) {
                out.writeUTF(t.name());
                out.writeInt(t.replicationFactor());
                out.writeInt(t.partitions().size());
                for (PartitionInfo p : t.partitions()) {
                    writeInts(out, p.replicas());
                    out.writeInt(p.leader());
                    out.writeInt(p.leaderEpoch());
                    writeInts(out, p.isr());
                }
            }
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ClusterView fromSnapshot(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int v = in.readInt();
        if (v != SNAPSHOT_VERSION) throw new IOException("unsupported controller snapshot version " + v);
        List<Integer> nodes = readInts(in);
        int nt = in.readInt();
        Map<String, TopicInfo> topics = new TreeMap<>();
        for (int i = 0; i < nt; i++) {
            String name = in.readUTF();
            int rf = in.readInt();
            int np = in.readInt();
            List<PartitionInfo> parts = new ArrayList<>(np);
            for (int p = 0; p < np; p++) {
                List<Integer> replicas = readInts(in);
                int leader = in.readInt();
                int epoch = in.readInt();
                parts.add(new PartitionInfo(replicas, leader, epoch, readInts(in)));
            }
            topics.put(name, new TopicInfo(name, rf, parts));
        }
        return new ClusterView(nodes, topics);
    }

    static void writeInts(DataOutputStream out, List<Integer> l) throws IOException {
        out.writeInt(l.size());
        for (int i : l) out.writeInt(i);
    }

    static List<Integer> readInts(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 1 << 20) throw new IOException("bad list length " + n);
        List<Integer> l = new ArrayList<>(n);
        for (int i = 0; i < n; i++) l.add(in.readInt());
        return l;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ClusterView v && nodes.equals(v.nodes) && topics.equals(v.topics);
    }

    @Override
    public int hashCode() {
        return 31 * nodes.hashCode() + topics.hashCode();
    }
}
