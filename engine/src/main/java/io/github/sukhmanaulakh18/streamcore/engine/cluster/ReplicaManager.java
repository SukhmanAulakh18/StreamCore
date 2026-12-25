package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.Broker;
import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.OffsetForLeaderEpochResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchRequest;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ReplicaFetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.replication.HighWatermarkCheckpoint;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The data path of replication on one node (ADR-0022): follower fetchers, divergence handling, the leader's
 * high watermark, ISR maintenance through the controller, and the checkpoints.
 *
 * <p>It reacts to {@link MetadataCache} changes. For each partition this node replicates it keeps a
 * {@link PartitionReplica}; a leader serves {@code REPLICA_FETCH} and {@code OFFSET_FOR_LEADER_EPOCH}, a
 * follower runs one {@link ReplicaFetcher} on its own platform thread. A background tick (100 ms) re-evaluates the
 * high watermark and the ISR of every partition this node leads, and writes the high watermark checkpoint
 * about every 500 ms and at graceful shutdown.
 */
public final class ReplicaManager implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ReplicaManager.class.getName());
    private static final long TICK_MILLIS = 100;
    private static final long CHECKPOINT_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private final ClusterConfig config;
    private final Broker broker;
    private final MetadataCache cache;
    private final ControllerClient controller;
    private final HighWatermarkCheckpoint checkpoint;
    private final Map<TopicPartition, Long> checkpointed;
    private final Map<TopicPartition, PartitionReplica> replicas = new ConcurrentHashMap<>();
    private final Map<TopicPartition, ReplicaFetcher> fetchers = new HashMap<>(); // guarded by itself
    private final Map<ReplicaFetcher, Thread> threads = new HashMap<>(); // guarded by fetchers
    private final ScheduledExecutorService scheduler;
    private volatile boolean closed;
    private volatile boolean fetchPaused;
    private volatile boolean isrMaintenancePaused;
    private long lastCheckpointNanos;
    private Map<TopicPartition, Long> lastWritten = Map.of();

    ReplicaManager(ClusterConfig config, Broker broker, MetadataCache cache, ControllerClient controller, Path dataDir)
            throws IOException {
        this.config = config;
        this.broker = broker;
        this.cache = cache;
        this.controller = controller;
        this.checkpoint = new HighWatermarkCheckpoint(dataDir);
        this.checkpointed = checkpoint.read();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "streamcore-replica-tick-" + config.nodeId());
            t.setDaemon(true);
            return t;
        });
    }

    void start() {
        cache.addListenerAndReplay(this::onPartitionChange);
        scheduler.scheduleWithFixedDelay(this::tick, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    int selfId() {
        return config.nodeId();
    }

    boolean isClosed() {
        return closed;
    }

    boolean fetchPaused() {
        return fetchPaused;
    }

    /**
     * Test seam: while paused, this node's follower fetchers send nothing, which makes it a slow or cut-off
     * follower for every partition it follows. Leader-side behaviour is unchanged.
     */
    public void setFetchPaused(boolean paused) {
        this.fetchPaused = paused;
    }

    /** Test seam: while paused, leaders neither shrink nor expand any ISR (for tests that drive ISR changes by hand). */
    public void setIsrMaintenancePaused(boolean paused) {
        this.isrMaintenancePaused = paused;
    }

    private PartitionReplica replica(TopicPartition tp) throws IOException {
        PartitionReplica r = replicas.get(tp);
        if (r != null) return r;
        synchronized (replicas) {
            r = replicas.get(tp);
            if (r == null) {
                LeaderEpochCache epochs = LeaderEpochCache.open(broker.partitionDir(tp));
                r = new PartitionReplica(tp, config.nodeId(), config.minInsyncReplicas(), broker.replicaLog(tp), epochs,
                        checkpointed.getOrDefault(tp, 0L));
                replicas.put(tp, r);
            }
            return r;
        }
    }

    private PartitionReplica existing(TopicPartition tp) {
        PartitionReplica r = replicas.get(tp);
        if (r == null) throw new io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderNotAvailableException(
                "node " + config.nodeId() + " has not started replicating " + tp);
        return r;
    }

    // ---- metadata changes (runs on the Raft apply thread: short, never blocks on Raft) ----

    private void onPartitionChange(TopicPartition tp, int leader, int epoch, List<Integer> isr) {
        if (closed) return;
        ClusterView.PartitionInfo info = cache.view().partition(tp.topic(), tp.partition());
        if (info == null || !info.replicas().contains(config.nodeId())) return;
        try {
            PartitionReplica r = replica(tp);
            if (leader == config.nodeId()) {
                if (r.becomeLeader(epoch, isr, info.replicas(), System.nanoTime())) cancelFetcher(tp);
            } else if (leader >= 0) {
                long gen = r.becomeFollower(leader, epoch, isr, info.replicas());
                if (gen >= 0) startFetcher(r, leader, epoch, gen);
            } else {
                r.stop(epoch);
                cancelFetcher(tp);
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "node " + config.nodeId() + " could not apply the change of " + tp + ": " + e, e);
        }
    }

    private void startFetcher(PartitionReplica r, int leader, int epoch, long gen) {
        ClusterConfig.Peer peer = config.peers().stream().filter(p -> p.id() == leader).findFirst().orElse(null);
        if (peer == null) return;
        ReplicaFetcher f = new ReplicaFetcher(this, r, peer, epoch, gen);
        synchronized (fetchers) {
            ReplicaFetcher old = fetchers.put(r.tp(), f);
            if (old != null) old.cancel();
            // A platform thread, not a virtual one: the client's blocking read happens inside a synchronized method,
            // which pins a virtual thread to its carrier (JDK 21). A few pinned fetchers would take every carrier and
            // starve the server's own virtual connection threads, including the ones that answer these fetches.
            threads.put(f, Thread.ofPlatform().daemon().name("streamcore-fetch-" + config.nodeId() + "-" + r.tp()).start(f));
        }
    }

    private void cancelFetcher(TopicPartition tp) {
        synchronized (fetchers) {
            ReplicaFetcher old = fetchers.remove(tp);
            if (old != null) old.cancel();
        }
    }

    // ---- leader-side API used by the wire server ----

    /** Throws unless this node is the started leader of {@code tp} at {@code viewEpoch}. */
    public void requireLeader(TopicPartition tp, int viewEpoch) {
        existing(tp).requireLeader(viewEpoch);
    }

    /** Checks a produce can start: started leader and, for {@code acks=all}, an ISR of at least min.insync. */
    public void checkProduce(TopicPartition tp, int viewEpoch, boolean acksAll) {
        PartitionReplica r = existing(tp);
        r.requireLeader(viewEpoch);
        if (acksAll) r.requireMinIsr();
    }

    /** Completes when the high watermark reaches {@code endOffset}; fails if leadership is lost first. */
    public CompletableFuture<Void> awaitHighWatermark(TopicPartition tp, long endOffset) {
        return existing(tp).awaitHighWatermark(endOffset);
    }

    /** Drops a wait that timed out. */
    public void abandon(TopicPartition tp, CompletableFuture<Void> f) {
        PartitionReplica r = replicas.get(tp);
        if (r != null) r.forget(f);
    }

    public long highWatermark(TopicPartition tp) {
        return existing(tp).highWatermark();
    }

    public ReplicaFetchResponse replicaFetch(ReplicaFetchRequest r, int viewEpoch, int maxBytes) throws IOException {
        return existing(new TopicPartition(r.topic(), r.partition())).fetch(r, viewEpoch, maxBytes, System.nanoTime());
    }

    public OffsetForLeaderEpochResponse offsetForLeaderEpoch(OffsetForLeaderEpochRequest r, int viewEpoch) {
        LeaderEpochCache.EpochEnd e = existing(new TopicPartition(r.topic(), r.partition()))
                .endOffsetFor(viewEpoch, r.requestedEpoch());
        return new OffsetForLeaderEpochResponse(e.epoch(), e.endOffset());
    }

    // ---- observation (tests and diagnostics) ----

    /** This node's high watermark of a partition it replicates; -1 if it does not replicate it (yet). */
    public long highWatermarkOrMinusOne(TopicPartition tp) {
        PartitionReplica r = replicas.get(tp);
        return r == null ? -1 : r.highWatermark();
    }

    /** The ISR as this node's replica state knows it; empty if unknown. */
    public List<Integer> isr(TopicPartition tp) {
        PartitionReplica r = replicas.get(tp);
        return r == null ? List.of() : r.isr();
    }

    /** True once a replica stopped after a violated invariant (for example a truncate below the HW). */
    public boolean failed(TopicPartition tp) {
        PartitionReplica r = replicas.get(tp);
        return r != null && r.failed();
    }

    /** Why the replica of {@code tp} stopped, or null if it has not. */
    public String failureReason(TopicPartition tp) {
        PartitionReplica r = replicas.get(tp);
        return r == null ? null : r.failureReason();
    }

    // ---- background work ----

    private void tick() {
        if (closed) return;
        try {
            long now = System.nanoTime();
            long lag = config.replicaLagTime().toNanos();
            for (PartitionReplica r : replicas.values()) {
                if (r.role() != PartitionReplica.Role.LEADER) continue;
                r.refresh();
                if (isrMaintenancePaused) continue;
                PartitionReplica.IsrProposal p = r.proposeIsrChange(now, lag);
                if (p != null) Thread.ofPlatform().daemon().name("streamcore-isr-" + r.tp()).start(() -> submitIsrChange(r, p));
            }
            if (now - lastCheckpointNanos >= CHECKPOINT_EVERY_NANOS) {
                lastCheckpointNanos = now;
                writeCheckpoint();
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "replica tick failed: " + e);
        }
    }

    private void submitIsrChange(PartitionReplica r, PartitionReplica.IsrProposal p) {
        Boolean accepted = null;
        boolean fenced = false;
        try {
            ControllerClient.Reply reply = controller.send(
                    new Command.ChangeIsr(r.tp().topic(), r.tp().partition(), p.isr(), p.epoch(), config.nodeId()));
            accepted = reply.accepted();
            if (!accepted) {
                // "stale epoch" or "not the leader": the controller has moved on, so this node must stop leading.
                fenced = reply.reason().contains("stale epoch") || reply.reason().contains("not the leader");
                LOG.log(System.Logger.Level.INFO, "ISR change of " + r.tp() + " rejected: " + reply.reason());
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "ISR change of " + r.tp() + " not committed: " + e);
        } finally {
            r.isrChangeDone(p, accepted);
            if (fenced) r.fence(p.epoch());
        }
    }

    private synchronized void writeCheckpoint() {
        Map<TopicPartition, Long> now = new HashMap<>();
        for (PartitionReplica r : replicas.values()) now.put(r.tp(), r.highWatermark());
        if (now.equals(lastWritten) || now.isEmpty()) return;
        try {
            checkpoint.write(now);
            lastWritten = now;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "could not write the high watermark checkpoint: " + e);
        }
    }

    /** Stops fetchers and the tick. A graceful close also writes the final checkpoint. */
    public void close(boolean graceful) {
        if (closed) return;
        closed = true;
        scheduler.shutdownNow();
        List<Thread> toJoin;
        synchronized (fetchers) {
            for (ReplicaFetcher f : fetchers.values()) f.cancel();
            toJoin = List.copyOf(threads.values());
            fetchers.clear();
            threads.clear();
        }
        for (Thread t : toJoin) {
            try {
                t.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (PartitionReplica r : replicas.values()) r.stop(Integer.MAX_VALUE);
        if (graceful) writeCheckpoint();
    }

    @Override
    public void close() {
        close(true);
    }
}
