package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Failure detection and leader election. Active only while this node is the Raft leader (the controller).
 *
 * <p>Heartbeat times live in memory only. A node is live if it was heard within {@code sessionTimeout}; the
 * controller itself is always live. A new controller (a new Raft term of this node's leadership) waits one
 * full session timeout before it acts, so it cannot declare a node dead for a heartbeat it was never in a
 * position to receive.
 */
final class ControllerLogic {
    private static final System.Logger LOG = System.getLogger(ControllerLogic.class.getName());

    private final int self;
    private final long sessionTimeoutNanos;
    private final MetadataCache cache;
    private final ControllerClient client;
    private final LongSupplier clock; // nanoTime
    private final Map<Integer, Long> lastHeartbeat = new ConcurrentHashMap<>();
    private long actingTerm = -1;
    private long actingSince;

    ControllerLogic(int self, Duration sessionTimeout, MetadataCache cache, ControllerClient client, LongSupplier clock) {
        this.self = self;
        this.sessionTimeoutNanos = sessionTimeout.toNanos();
        this.cache = cache;
        this.client = client;
        this.clock = clock;
    }

    void onHeartbeat(int node) {
        lastHeartbeat.put(node, clock.getAsLong());
    }

    boolean isLive(int node, long now) {
        if (node == self) return true;
        Long t = lastHeartbeat.get(node);
        return t != null && now - t < sessionTimeoutNanos;
    }

    /**
     * One pass. {@code leaderTerm} is the current Raft term if this node is a ready Raft leader, else -1.
     * Returns the number of commands committed or rejected.
     */
    int tick(long leaderTerm) {
        if (leaderTerm < 0) {
            actingTerm = -1;
            return 0;
        }
        long now = clock.getAsLong();
        if (leaderTerm != actingTerm) {
            actingTerm = leaderTerm;
            actingSince = now;
        }
        if (now - actingSince < sessionTimeoutNanos) return 0;
        int sent = 0;
        for (ClusterView.TopicInfo t : cache.view().topics().values()) {
            for (int p = 0; p < t.partitions().size(); p++) {
                ClusterView.PartitionInfo info = t.partitions().get(p);
                Command.ElectLeader cmd = electionFor(t.name(), p, info, now);
                if (cmd == null) continue;
                try {
                    ControllerClient.Reply r = client.send(cmd);
                    sent++;
                    if (!r.accepted()) LOG.log(System.Logger.Level.DEBUG, "election rejected: " + cmd + ": " + r.reason());
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.WARNING, "could not commit " + cmd + ": " + e);
                    return sent;
                }
            }
        }
        return sent;
    }

    /** The first live ISR member in replica order, other than the current leader; -1 if none. */
    private Command.ElectLeader electionFor(String topic, int partition, ClusterView.PartitionInfo info, long now) {
        boolean leaderDead = info.leader() >= 0 && !isLive(info.leader(), now);
        boolean leaderless = info.leader() < 0;
        if (!leaderDead && !leaderless) return null;
        int candidate = -1;
        for (int r : info.replicas()) {
            if (r != info.leader() && info.isr().contains(r) && isLive(r, now)) {
                candidate = r;
                break;
            }
        }
        if (leaderless && candidate < 0) return null; // nothing to do until an ISR member returns
        return new Command.ElectLeader(topic, partition, candidate, info.leaderEpoch());
    }

    List<Integer> liveNodes() {
        long now = clock.getAsLong();
        List<Integer> out = new ArrayList<>();
        for (int n : cache.view().nodes()) if (isLive(n, now)) out.add(n);
        return out;
    }
}
