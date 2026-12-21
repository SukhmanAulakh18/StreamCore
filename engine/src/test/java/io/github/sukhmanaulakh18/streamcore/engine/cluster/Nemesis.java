package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Seeded fault scheduler. One platform thread injects faults at random times until the deadline, each with a
 * random duration, then heals everything. The schedule (which faults, targets, gaps and durations) is a function of
 * the seed alone; what the cluster does in reaction depends on timing, so a seed reproduces the schedule and usually
 * the failure, not the exact interleaving.
 *
 * <p>At most one node is killed at a time and at most one node is cut off from the others at a time. A kill and a
 * partition can overlap, so the cluster may briefly have no majority: safety must hold then, availability need not.
 */
final class Nemesis {
    enum Fault {
        KILL_FOLLOWER,
        KILL_LEADER,
        KILL_CONTROLLER,
        ISOLATE_LEADER,
        ISOLATE_NODE_FULL,
        PARTITION_PAIR,
        STALL_FETCH,
        SLOW_DISK
    }

    /** A timestamped event, kept for the failure timeline. */
    record Event(long atNanos, String text) {}

    private final ClusterHarness cluster;
    private final TopicPartition tp;
    private final long seed;
    private final Random random;
    private final long startNanos;
    private final ConcurrentLinkedQueue<Event> timeline;
    private final Map<Fault, Integer> injected = new EnumMap<>(Fault.class);
    private final PriorityQueue<Heal> heals = new PriorityQueue<>((a, b) -> Long.compare(a.atNanos, b.atNanos));
    private final int nodes;
    private final boolean[] slowDisk;
    private int killed = -1;
    private int isolated = -1;
    private Thread thread;
    private final AtomicBoolean stop = new AtomicBoolean();
    private volatile Throwable failure;

    private record Heal(long atNanos, String what, Runnable action) {}

    Nemesis(ClusterHarness cluster, TopicPartition tp, int nodes, long seed, long startNanos,
            ConcurrentLinkedQueue<Event> timeline) {
        this.cluster = cluster;
        this.tp = tp;
        this.nodes = nodes;
        this.seed = seed;
        this.random = new Random(seed);
        this.startNanos = startNanos;
        this.timeline = timeline;
        this.slowDisk = new boolean[nodes];
    }

    Map<Fault, Integer> injected() {
        return injected;
    }

    Throwable failure() {
        return failure;
    }

    void log(String text) {
        timeline.add(new Event(System.nanoTime(), text));
    }

    /** Runs the schedule on its own thread for {@code duration}, then heals. */
    void start(Duration duration) {
        long end = System.nanoTime() + duration.toNanos();
        thread = new Thread(() -> run(end), "nemesis-" + seed);
        thread.setDaemon(true);
        thread.start();
    }

    /** Waits for the schedule to finish, all faults healed. */
    void join() throws InterruptedException {
        thread.join(Duration.ofSeconds(60).toMillis());
        if (thread.isAlive()) {
            stop.set(true);
            throw new AssertionError("nemesis did not finish within 60 s");
        }
    }

    private void run(long endNanos) {
        try {
            while (System.nanoTime() < endNanos && !stop.get()) {
                runDueHeals(System.nanoTime());
                inject();
                sleepUntilNextStep(endNanos);
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            try {
                healAll();
            } catch (Throwable t) {
                if (failure == null) failure = t;
            }
        }
    }

    private void sleepUntilNextStep(long endNanos) throws InterruptedException {
        long gapMs = 150 + random.nextInt(650);
        long wake = Math.min(endNanos, System.nanoTime() + gapMs * 1_000_000L);
        while (System.nanoTime() < wake && !stop.get()) {
            Thread.sleep(25);
            runDueHeals(System.nanoTime());
        }
    }

    private void runDueHeals(long now) {
        while (!heals.isEmpty() && heals.peek().atNanos <= now) {
            Heal h = heals.poll();
            log("heal " + h.what);
            h.action.run();
        }
    }

    private void healAll() {
        while (!heals.isEmpty()) {
            Heal h = heals.poll();
            log("heal " + h.what + " (end of fault phase)");
            h.action.run();
        }
        cluster.links().healAll();
        for (int i = 0; i < nodes; i++) {
            try {
                if (cluster.isRunning(i)) {
                    cluster.pauseFetch(i, false);
                    setDisk(i, Duration.ZERO);
                }
            } catch (RuntimeException ignored) {
                // node went away; nothing to heal
            }
        }
        for (int i = 0; i < nodes; i++) {
            if (!cluster.isRunning(i)) {
                try {
                    cluster.start(i);
                    log("restart node " + i + " (end of fault phase)");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        killed = -1;
        isolated = -1;
        log("all faults healed");
    }

    private int leaderOf() {
        for (ClusterNode n : cluster.running()) {
            try {
                ClusterView.PartitionInfo p = n.view().partition(tp.topic(), tp.partition());
                if (p != null && p.leader() >= 0 && cluster.isRunning(p.leader())) return p.leader();
            } catch (RuntimeException ignored) {
                // try the next node
            }
        }
        return -1;
    }

    private int randomNodeOtherThan(int avoid) {
        int n;
        do {
            n = random.nextInt(nodes);
        } while (n == avoid);
        return n;
    }

    private long durationMs(int min, int spread) {
        return min + random.nextInt(spread);
    }

    private void inject() {
        Fault f = Fault.values()[weighted()];
        // Draw every random number first so the schedule does not depend on cluster state.
        int pick = random.nextInt(nodes);
        long shortMs = durationMs(700, 2200);
        // Kills, isolations and partitions last longer than the 1.5 s session timeout so that elections really happen.
        long longMs = durationMs(1800, 2200);
        long ms = switch (f) {
            case STALL_FETCH, SLOW_DISK -> shortMs;
            default -> longMs;
        };
        int other = randomNodeOtherThan(pick);
        long diskMs = 40 + random.nextInt(260);
        switch (f) {
            case KILL_FOLLOWER, KILL_LEADER, KILL_CONTROLLER -> {
                if (killed >= 0) return;
                int target = switch (f) {
                    case KILL_LEADER -> leaderOf();
                    case KILL_CONTROLLER -> cluster.controllerId();
                    default -> pick;
                };
                if (target < 0 || !cluster.isRunning(target)) return;
                kill(f, target, ms);
            }
            case ISOLATE_LEADER, ISOLATE_NODE_FULL -> {
                if (isolated >= 0) return;
                int target = f == Fault.ISOLATE_LEADER ? leaderOf() : pick;
                if (target < 0) return;
                isolate(f, target, ms, f == Fault.ISOLATE_NODE_FULL);
            }
            case PARTITION_PAIR -> {
                if (isolated >= 0 || pick == other) return;
                int a = pick;
                int b = other;
                cluster.links().partition(a, b);
                count(f);
                log("inject " + f + " between " + a + " and " + b + " for " + ms + " ms");
                heals.add(new Heal(System.nanoTime() + ms * 1_000_000L, "partition " + a + "|" + b,
                        () -> cluster.links().heal(a, b)));
            }
            case STALL_FETCH -> {
                if (!cluster.isRunning(pick)) return;
                cluster.pauseFetch(pick, true);
                count(f);
                log("inject " + f + " on node " + pick + " for " + ms + " ms");
                heals.add(new Heal(System.nanoTime() + ms * 1_000_000L, "fetch stall on " + pick, () -> {
                    if (cluster.isRunning(pick)) cluster.pauseFetch(pick, false);
                }));
            }
            case SLOW_DISK -> {
                if (!cluster.isRunning(pick) || slowDisk[pick]) return;
                setDisk(pick, Duration.ofMillis(diskMs));
                slowDisk[pick] = true;
                count(f);
                log("inject " + f + " on node " + pick + ": " + diskMs + " ms per append for " + ms + " ms");
                heals.add(new Heal(System.nanoTime() + ms * 1_000_000L, "slow disk on " + pick, () -> {
                    slowDisk[pick] = false;
                    if (cluster.isRunning(pick)) setDisk(pick, Duration.ZERO);
                }));
            }
        }
    }

    private int weighted() {
        int r = random.nextInt(100);
        if (r < 14) return Fault.KILL_FOLLOWER.ordinal();
        if (r < 28) return Fault.KILL_LEADER.ordinal();
        if (r < 36) return Fault.KILL_CONTROLLER.ordinal();
        if (r < 52) return Fault.ISOLATE_LEADER.ordinal();
        if (r < 62) return Fault.ISOLATE_NODE_FULL.ordinal();
        if (r < 72) return Fault.PARTITION_PAIR.ordinal();
        if (r < 87) return Fault.STALL_FETCH.ordinal();
        return Fault.SLOW_DISK.ordinal();
    }

    private void kill(Fault f, int target, long ms) {
        try {
            cluster.kill(target);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        killed = target;
        count(f);
        log("inject " + f + ": kill node " + target + ", restart in " + ms + " ms");
        heals.add(new Heal(System.nanoTime() + ms * 1_000_000L, "restart node " + target, () -> {
            try {
                if (!cluster.isRunning(target)) cluster.start(target);
                if (slowDisk[target]) setDisk(target, Duration.ZERO);
                slowDisk[target] = false;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            killed = -1;
        }));
    }

    private void isolate(Fault f, int target, long ms, boolean full) {
        List<Integer> others = new ArrayList<>();
        for (int i = 0; i < nodes; i++) if (i != target) others.add(i);
        for (int o : others) cluster.links().partition(target, o);
        if (full) for (int o : others) if (cluster.isRunning(o)) cluster.pauseFetch(o, true);
        isolated = target;
        count(f);
        log("inject " + f + ": node " + target + " cut off on the Raft links" + (full ? " and the others stop fetching" : "")
                + " for " + ms + " ms");
        heals.add(new Heal(System.nanoTime() + ms * 1_000_000L, "isolation of " + target, () -> {
            for (int o : others) {
                cluster.links().heal(target, o);
                if (full && cluster.isRunning(o)) cluster.pauseFetch(o, false);
            }
            isolated = -1;
        }));
    }

    private void setDisk(int node, Duration d) {
        try {
            cluster.node(node).broker().replicaLog(tp).setAppendDelayForTesting(d);
        } catch (RuntimeException e) {
            // the node or its log is not there (yet); nothing to slow
        }
    }

    private void count(Fault f) {
        synchronized (injected) {
            injected.merge(f, 1, Integer::sum);
        }
    }

    long startNanos() {
        return startNanos;
    }
}
