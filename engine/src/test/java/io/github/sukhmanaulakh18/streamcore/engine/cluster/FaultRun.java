package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Ack;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.HwSample;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Obs;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.Rec;
import io.github.sukhmanaulakh18.streamcore.engine.cluster.HistoryChecker.ReplicaLog;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchedRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One seeded fault run: a 3-node cluster, a replicated topic (RF 3, min.insync 2), concurrent producers
 * ({@code acks=all} and {@code acks=1}), consumers, a high watermark sampler and a {@link Nemesis}; then every
 * fault healed, a settle period, and an offline check of the recorded history ({@link HistoryChecker}).
 *
 * <p>All threads here are platform threads: the client blocks inside synchronized methods, which pins a virtual
 * thread to its carrier (found in M7.3).
 */
final class FaultRun {
    static final String TOPIC = "ft";
    static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final Duration SESSION = Duration.ofMillis(1500);
    private static final Duration LAG = Duration.ofMillis(1500);
    private static final Duration WAIT = Duration.ofSeconds(40);
    private static final Duration SETTLE_DEADLINE = Duration.ofSeconds(25);
    private static final int NODES = 3;
    private static final int ACKS_ALL_PRODUCERS = 3;
    private static final int ACKS_ONE_PRODUCERS = 1;

    /** Outcome of one seed. */
    record Outcome(
            long seed,
            List<String> violations,
            HistoryChecker.Stats stats,
            Map<Nemesis.Fault, Integer> faults,
            Map<String, Integer> producerErrors,
            int produceAttempts,
            int gaveUp,
            long totalMillis,
            long settleMillis,
            String timeline) {
        boolean ok() {
            return violations.isEmpty();
        }

        String report() {
            StringBuilder sb = new StringBuilder();
            sb.append("FAULT RUN FAILED, seed=").append(seed).append(" (rerun: -Dfaults.seed=").append(seed).append(")\n");
            for (String v : violations) sb.append("  VIOLATION: ").append(v).append('\n');
            sb.append("  stats: ").append(stats).append('\n');
            sb.append("  faults injected: ").append(faults).append('\n');
            sb.append("  producer errors: ").append(producerErrors).append(", gave up ").append(gaveUp).append(" batches\n");
            sb.append("  timeline (ms since start of the fault phase):\n").append(timeline);
            return sb.toString();
        }
    }

    private final long seed;
    private final Path dir;
    private final Duration faultPhase;
    private final long t0 = System.nanoTime();
    private final ConcurrentLinkedQueue<Nemesis.Event> timeline = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Ack> acks = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Obs> observations = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<HwSample> samples = new ConcurrentLinkedQueue<>();
    private final Map<String, Integer> errors = new ConcurrentHashMap<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger gaveUp = new AtomicInteger();
    private final AtomicBoolean producersStop = new AtomicBoolean();
    private final AtomicBoolean observersStop = new AtomicBoolean();
    private final IdentityHashMap<ClusterNode, Integer> incarnations = new IdentityHashMap<>();
    private ClusterHarness cluster;

    FaultRun(long seed, Path dir, Duration faultPhase) {
        this.seed = seed;
        this.dir = dir;
        this.faultPhase = faultPhase;
    }

    Outcome run() {
        List<String> violations = new ArrayList<>();
        Nemesis[] nemesisRef = new Nemesis[1];
        long[] phaseRef = new long[] {System.nanoTime()};
        try {
            return runChecked(violations, nemesisRef, phaseRef);
        } catch (Exception | AssertionError e) {
            // A run that could not complete is reported as failed with its timeline, never skipped.
            StringBuilder cause = new StringBuilder("run aborted: " + e);
            for (Throwable t = e.getCause(); t != null && t != t.getCause(); t = t.getCause()) cause.append(" <- ").append(t);
            violations.add(cause.toString());
            Map<Nemesis.Fault, Integer> faults = nemesisRef[0] == null ? Map.of() : new TreeMap<>(nemesisRef[0].injected());
            return new Outcome(seed, violations, new HistoryChecker.Stats(0, 0, 0, 0, 0, 0, 0, 0), faults,
                    new TreeMap<>(errors), attempts.get(), gaveUp.get(), (System.nanoTime() - t0) / 1_000_000, 0,
                    renderTimeline(phaseRef[0]));
        } finally {
            producersStop.set(true);
            observersStop.set(true);
        }
    }

    private Outcome runChecked(List<String> violations, Nemesis[] nemesisRef, long[] phaseRef) throws Exception {
        Nemesis nemesis;
        HistoryChecker.Result result = null;
        long settleMillis = 0;
        long phaseStart;
        try (ClusterHarness h = new ClusterHarness(dir, NODES, SESSION, 1000, LAG)) {
            cluster = h;
            setUp();
            phaseStart = System.nanoTime();
            phaseRef[0] = phaseStart;
            nemesis = new Nemesis(h, TP, NODES, seed, phaseStart, timeline);
            nemesisRef[0] = nemesis;
            List<Thread> threads = new ArrayList<>();
            for (int p = 0; p < ACKS_ALL_PRODUCERS + ACKS_ONE_PRODUCERS; p++) {
                short acks = p < ACKS_ALL_PRODUCERS ? ProduceRequest.ACKS_ALL : ProduceRequest.ACKS_LEADER;
                threads.add(thread("producer-" + p, producer(p, acks, new Random(seed * 31 + p))));
            }
            threads.add(thread("consumer-inc", consumer(100, false)));
            threads.add(thread("consumer-full", consumer(101, true)));
            threads.add(thread("hw-sampler", this::sampleLoop));
            nemesis.log("fault phase starts: seed " + seed + ", " + faultPhase.toMillis() + " ms");
            nemesis.start(faultPhase);
            nemesis.join();
            if (nemesis.failure() != null) violations.add("nemesis failed: " + nemesis.failure());
            producersStop.set(true);
            for (Thread t : threads) if (t.getName().startsWith("producer")) join(t, violations);
            long settleStart = System.nanoTime();
            nemesis.log("settle starts");
            String settleProblem = settle();
            settleMillis = (System.nanoTime() - settleStart) / 1_000_000;
            observersStop.set(true);
            for (Thread t : threads) if (!t.getName().startsWith("producer")) join(t, violations);
            if (settleProblem != null) violations.add(settleProblem);
            else result = checkFinal(violations);
        } finally {
            producersStop.set(true);
            observersStop.set(true);
        }
        HistoryChecker.Stats stats = result == null ? new HistoryChecker.Stats(0, 0, 0, 0, 0, 0, 0, 0) : result.stats();
        if (result != null) violations.addAll(result.violations());
        Map<Nemesis.Fault, Integer> faults = new TreeMap<>(nemesis.injected());
        long total = (System.nanoTime() - t0) / 1_000_000;
        return new Outcome(seed, violations, stats, faults, new TreeMap<>(errors), attempts.get(), gaveUp.get(), total,
                settleMillis, violations.isEmpty() ? "" : renderTimeline(phaseStart));
    }

    private String renderTimeline(long from) {
        StringBuilder sb = new StringBuilder();
        for (Nemesis.Event e : timeline) {
            sb.append(String.format("    %6d  %s%n", (e.atNanos() - from) / 1_000_000, e.text()));
        }
        return sb.toString();
    }

    private static Thread thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void join(Thread t, List<String> violations) throws InterruptedException {
        t.join(Duration.ofSeconds(30).toMillis());
        if (t.isAlive()) violations.add("thread " + t.getName() + " did not stop within 30 s");
    }

    private void note(String text) {
        timeline.add(new Nemesis.Event(System.nanoTime(), text));
    }

    // ---- setup ----

    private void setUp() throws IOException {
        ClusterHarness h = cluster;
        h.awaitController(WAIT);
        h.awaitRegistered(NODES, WAIT);
        ClusterHarness.await("topic created", WAIT, () -> {
            try {
                h.node(0).createTopic(TOPIC, 1);
                return true;
            } catch (IOException e) {
                return false;
            }
        });
        ClusterHarness.await("leader started", WAIT, () -> {
            ClusterView.PartitionInfo p = h.node(0).view().partition(TOPIC, 0);
            if (p == null || p.leader() < 0) return false;
            try {
                h.node(p.leader()).replicas().requireLeader(TP, p.leaderEpoch());
                return h.running().stream().allMatch(n -> n.replicas().highWatermarkOrMinusOne(TP) >= 0);
            } catch (RuntimeException e) {
                return false;
            }
        });
    }

    // ---- workload ----

    /** {node, epoch} of the current leader in the view of some running node, or null. */
    private int[] findLeader(Random rnd) {
        List<ClusterNode> running = cluster.running();
        if (running.isEmpty()) return null;
        int start = rnd.nextInt(running.size());
        for (int i = 0; i < running.size(); i++) {
            try {
                ClusterView.PartitionInfo p = running.get((start + i) % running.size()).view().partition(TOPIC, 0);
                if (p != null && p.leader() >= 0 && cluster.isRunning(p.leader())) return new int[] {p.leader(), p.leaderEpoch()};
            } catch (RuntimeException ignored) {
                // node is shutting down
            }
        }
        return null;
    }

    private void error(String what) {
        errors.merge(what, 1, Integer::sum);
    }

    private Runnable producer(int id, short acksMode, Random rnd) {
        return () -> {
            StreamCoreClient client = null;
            int clientPort = -1;
            long seq = 0;
            try {
                while (!producersStop.get()) {
                    int n = 1 + rnd.nextInt(3);
                    List<ProduceRecord> batch = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        batch.add(new ProduceRecord(System.currentTimeMillis(), bytes("k" + id),
                                bytes(HistoryChecker.value(id, seq + i))));
                    }
                    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
                    boolean done = false;
                    while (!done && System.nanoTime() < deadline && !producersStop.get()) {
                        int[] leader = findLeader(rnd);
                        if (leader == null) {
                            pause(40);
                            continue;
                        }
                        attempts.incrementAndGet();
                        try {
                            int port = cluster.dataPort(leader[0]);
                            if (client == null || port != clientPort) {
                                closeQuietly(client);
                                client = StreamCoreClient.connect("127.0.0.1", port, Duration.ofSeconds(4));
                                clientPort = port;
                            }
                            long base = client.produceBatch(TOPIC, 0, batch, leader[1], acksMode).baseOffset();
                            long now = System.nanoTime();
                            for (int i = 0; i < n; i++) acks.add(new Ack(id, seq + i, acksMode, base + i, now));
                            done = true;
                        } catch (StreamCoreException e) {
                            error(e.code().name());
                            pause(30 + rnd.nextInt(60));
                        } catch (IOException e) {
                            error("IO:" + e.getClass().getSimpleName());
                            closeQuietly(client);
                            client = null;
                            pause(30 + rnd.nextInt(60));
                        } catch (RuntimeException e) {
                            error("RT:" + e.getClass().getSimpleName());
                            pause(30);
                        }
                    }
                    if (!done && !producersStop.get()) {
                        gaveUp.incrementAndGet();
                        note("producer " + id + " gave up seq " + seq + ".." + (seq + n - 1));
                    }
                    seq += n;
                    // acks=1 acknowledges at the local append and would otherwise flood the log with records
                    if (acksMode == ProduceRequest.ACKS_LEADER) pause(8);
                }
            } finally {
                closeQuietly(client);
            }
        };
    }

    private Runnable consumer(int id, boolean fullEveryPass) {
        return () -> {
            Random rnd = new Random(seed * 17 + id);
            long next = 0;
            while (!observersStop.get()) {
                if (fullEveryPass) next = 0;
                next = readPass(id, next, rnd);
                pause(fullEveryPass ? 700 : 250);
            }
        };
    }

    /** Reads from the leader until it has nothing more; returns the next offset to read. */
    private long readPass(int id, long from, Random rnd) {
        int[] leader = findLeader(rnd);
        if (leader == null) return from;
        long next = from;
        try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", cluster.dataPort(leader[0]), Duration.ofSeconds(4))) {
            for (int i = 0; i < 200; i++) {
                FetchResponse r = c.fetch(TOPIC, 0, next, 64 << 10, leader[1]);
                long now = System.nanoTime();
                if (r.records().isEmpty()) break;
                for (FetchedRecord fr : r.records()) {
                    observations.add(new Obs(id, fr.offset(), new String(fr.value(), StandardCharsets.UTF_8), r.endOffset(), now));
                    next = fr.offset() + 1;
                }
            }
        } catch (StreamCoreException e) {
            error("consumer:" + e.code().name());
        } catch (IOException | RuntimeException e) {
            error("consumer:" + e.getClass().getSimpleName());
        }
        return next;
    }

    private void sampleLoop() {
        while (!observersStop.get()) {
            for (ClusterNode n : cluster.running()) {
                try {
                    ClusterView.PartitionInfo before = n.view().partition(TOPIC, 0);
                    if (before == null || before.leader() != n.nodeId()) continue;
                    long hw = n.replicas().highWatermarkOrMinusOne(TP);
                    ClusterView.PartitionInfo after = n.view().partition(TOPIC, 0);
                    if (hw < 0 || after == null || after.leader() != n.nodeId() || after.leaderEpoch() != before.leaderEpoch()) continue;
                    int inc;
                    synchronized (incarnations) {
                        inc = incarnations.computeIfAbsent(n, k -> incarnations.size() + 1);
                    }
                    samples.add(new HwSample(n.nodeId(), before.leaderEpoch(), inc, hw, System.nanoTime()));
                } catch (RuntimeException ignored) {
                    // node is going down
                }
            }
            pause(25);
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(StreamCoreClient c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // best effort
        }
    }

    // ---- settle and final capture ----

    /** Waits until all nodes run, the ISR is complete and every log and HW is equal. Returns a problem or null. */
    private String settle() {
        try {
            ClusterHarness.await("cluster to converge", SETTLE_DEADLINE, () -> {
                int c = cluster.controllerId();
                if (c < 0) return false;
                ClusterView.PartitionInfo p = cluster.node(c).view().partition(TOPIC, 0);
                if (p == null || p.leader() < 0 || p.isr().size() != NODES) return false;
                long end = -2;
                for (int i = 0; i < NODES; i++) {
                    ClusterNode n = cluster.node(i);
                    long leo = n.broker().endOffset(TP);
                    if (end == -2) end = leo;
                    if (leo != end || n.replicas().highWatermarkOrMinusOne(TP) != end) return false;
                }
                return true;
            });
            return null;
        } catch (AssertionError e) {
            return "cluster did not converge within " + SETTLE_DEADLINE.toSeconds() + " s of the last fault healing: "
                    + describeNodes();
        }
    }

    private String describeNodes() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < NODES; i++) {
            try {
                ClusterNode n = cluster.node(i);
                ClusterView.PartitionInfo p = n.view().partition(TOPIC, 0);
                sb.append("node ").append(i).append("[fetchPaused=").append(n.replicas().fetchPaused()).append(" leo=").append(n.broker().endOffset(TP)).append(" hw=")
                        .append(n.replicas().highWatermarkOrMinusOne(TP)).append(" failed=").append(n.replicas().failed(TP));
                String why = n.replicas().failureReason(TP);
                if (why != null) sb.append("(why=").append(why).append(")");
                sb
                        .append(" view=").append(p).append("] ");
            } catch (RuntimeException e) {
                sb.append("node ").append(i).append("[").append(e).append("] ");
            }
        }
        // Where the follower fetcher threads are (sleeping in a pause, in a network read, reconciling, ...).
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            if (!e.getKey().getName().startsWith("streamcore-fetch-")) continue;
            sb.append("\n  ").append(e.getKey().getName()).append(" ").append(e.getKey().getState());
            StackTraceElement[] st = e.getValue();
            for (int i = 0; i < Math.min(8, st.length); i++) sb.append("\n      at ").append(st[i]);
        }
        return sb.toString();
    }

    private HistoryChecker.Result checkFinal(List<String> violations) throws IOException {
        int c = cluster.controllerId();
        ClusterView.PartitionInfo p = cluster.node(c).view().partition(TOPIC, 0);
        int leader = p.leader();
        long finalHw = cluster.node(leader).replicas().highWatermarkOrMinusOne(TP);
        // A last consumer read, after everything settled.
        readPass(102, 0, new Random(seed));
        List<ReplicaLog> logs = new ArrayList<>();
        for (int i = 0; i < NODES; i++) {
            ClusterNode n = cluster.node(i);
            if (n.replicas().failed(TP)) violations.add("replica on node " + i + " stopped after a violated invariant");
            Log log = n.broker().replicaLog(TP);
            try {
                log.verify();
            } catch (IOException | RuntimeException e) {
                violations.add("CRC/format verification failed on node " + i + ": " + e);
            }
            logs.add(new ReplicaLog(i, read(log, finalHw)));
        }
        List<Ack> a = new ArrayList<>(acks);
        List<Obs> o = new ArrayList<>(observations);
        List<HwSample> s = new ArrayList<>(samples);
        return HistoryChecker.check(new HistoryChecker.History(a, o, s, logs, leader, finalHw));
    }

    private static List<Rec> read(Log log, long below) throws IOException {
        List<Rec> out = new ArrayList<>();
        long next = log.startOffset();
        while (next < below && next < log.endOffset()) {
            List<io.github.sukhmanaulakh18.streamcore.engine.log.Record> part = log.read(next, 1 << 20);
            if (part.isEmpty()) break;
            for (io.github.sukhmanaulakh18.streamcore.engine.log.Record r : part) {
                if (r.offset() >= below) return out;
                out.add(new Rec(r.offset(), r.timestamp(), r.key() == null ? "" : new String(r.key(), StandardCharsets.UTF_8),
                        new String(r.value(), StandardCharsets.UTF_8)));
            }
            next = part.getLast().offset() + 1;
        }
        return out;
    }
}
