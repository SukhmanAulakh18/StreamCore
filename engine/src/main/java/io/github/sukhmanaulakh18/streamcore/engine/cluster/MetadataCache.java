package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A node's local copy of the controller metadata. Every node is a Raft peer and applies the committed log
 * itself, so the cache is replaced from the state machine after each applied command, without any network
 * call. It can lag the controller by the time it takes this node to apply the entry.
 */
public final class MetadataCache {
    /** Called on the state machine's apply thread: keep it short and never block on Raft from it. */
    public interface PartitionListener {
        void onPartitionChange(TopicPartition tp, int leader, int leaderEpoch, List<Integer> isr);
    }

    private volatile ClusterView view = ClusterView.EMPTY;
    private final List<PartitionListener> listeners = new CopyOnWriteArrayList<>();

    public ClusterView view() {
        return view;
    }

    public void addListener(PartitionListener l) {
        listeners.add(l);
    }

    /** Adds {@code l} and tells it every partition as it is now, so that it misses nothing in between. */
    public synchronized void addListenerAndReplay(PartitionListener l) {
        listeners.add(l);
        for (ClusterView.TopicInfo t : view.topics().values()) {
            for (int p = 0; p < t.partitions().size(); p++) {
                ClusterView.PartitionInfo now = t.partitions().get(p);
                l.onPartitionChange(new TopicPartition(t.name(), p), now.leader(), now.leaderEpoch(), now.isr());
            }
        }
    }

    /** Installs {@code next} and notifies listeners of every partition that is new or changed. */
    public synchronized void update(ClusterView next) {
        ClusterView old = view;
        view = next;
        if (old.equals(next)) return;
        for (ClusterView.TopicInfo t : next.topics().values()) {
            ClusterView.TopicInfo before = old.topics().get(t.name());
            for (int p = 0; p < t.partitions().size(); p++) {
                ClusterView.PartitionInfo now = t.partitions().get(p);
                if (before != null && p < before.partitions().size() && before.partitions().get(p).equals(now)) continue;
                for (PartitionListener l : listeners) {
                    try {
                        l.onPartitionChange(new TopicPartition(t.name(), p), now.leader(), now.leaderEpoch(), now.isr());
                    } catch (RuntimeException e) {
                        System.getLogger(MetadataCache.class.getName())
                                .log(System.Logger.Level.WARNING, "partition listener failed: " + e);
                    }
                }
            }
        }
    }
}
