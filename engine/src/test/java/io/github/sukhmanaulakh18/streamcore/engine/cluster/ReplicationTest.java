package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.log.Log;
import io.github.sukhmanaulakh18.streamcore.engine.log.LogConfig;
import io.github.sukhmanaulakh18.streamcore.engine.log.Record;
import io.github.sukhmanaulakh18.streamcore.engine.log.RecordFormat;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.FetchedRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRequest;
import io.github.sukhmanaulakh18.streamcore.engine.replication.HighWatermarkCheckpoint;
import io.github.sukhmanaulakh18.streamcore.engine.replication.LeaderEpochCache;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Replication data path (M7.3) on a real in-process cluster. Faults: followers whose fetchers are paused
 * ({@link ClusterHarness#pauseFetch}), Raft links dropped with the {@link LinkFilter}, and node kills. Every wait
 * has a deadline; a test fails rather than hangs.
 */
@Timeout(180)
class ReplicationTest {
    private static final Duration SESSION = Duration.ofMillis(1500);
    private static final Duration LAG = Duration.ofMillis(1500);
    private static final Duration WAIT = Duration.ofSeconds(40);
    private static final String TOPIC = "rep";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);

    @TempDir Path dir;

    // ---- helpers ----

    private ClusterHarness cluster() throws IOException {
        ClusterHarness h = new ClusterHarness(dir, 3, SESSION, 1000, LAG);
        h.awaitController(WAIT);
        h.awaitRegistered(3, WAIT);
        ClusterHarness.await("topic created", WAIT, () -> {
            try {
                h.node(0).createTopic(TOPIC, 1);
                return true;
            } catch (IOException e) {
                return false;
            }
        });
        // Every replica knows its role and the leader has started its epoch.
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
        return h;
    }

    private static ClusterView.PartitionInfo info(ClusterHarness h) {
        return h.node(h.controllerId()).view().partition(TOPIC, 0);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<ProduceRecord> recs(String prefix, int from, int count) {
        List<ProduceRecord> out = new ArrayList<>();
        for (int i = from; i < from + count; i++) out.add(new ProduceRecord(1_000_000L + i, b("k" + i), b(prefix + i)));
        return out;
    }

    /** One produce to a node, retrying retriable errors (leader not started yet, ISR changes) until the deadline. */
    private static long produce(ClusterHarness h, int node, List<ProduceRecord> records, int epoch, short acks) {
        long[] base = new long[1];
        ClusterHarness.await("produce to node " + node, WAIT, () -> {
            try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(node), Duration.ofSeconds(30))) {
                base[0] = c.produceBatch(TOPIC, 0, records, epoch, acks).baseOffset();
                return true;
            } catch (StreamCoreException e) {
                if (e.retriable()) return false;
                throw e;
            } catch (IOException e) {
                return false;
            }
        });
        return base[0];
    }

    private static ErrorCode produceError(ClusterHarness h, int node, int epoch, short acks) throws IOException {
        try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(node), Duration.ofSeconds(30))) {
            c.produceBatch(TOPIC, 0, recs("x", 0, 1), epoch, acks);
            return ErrorCode.NONE;
        } catch (StreamCoreException e) {
            return e.code();
        }
    }

    private static FetchResponse fetch(ClusterHarness h, int node, long offset) throws IOException {
        try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(node), Duration.ofSeconds(10))) {
            return c.fetch(TOPIC, 0, offset, 1 << 20);
        }
    }

    private static List<Record> logOf(ClusterHarness h, int node) throws IOException {
        Log log = h.node(node).broker().replicaLog(TP);
        List<Record> all = new ArrayList<>();
        long next = log.startOffset();
        while (next < log.endOffset()) {
            List<Record> part = log.read(next, 1 << 20);
            all.addAll(part);
            next = part.getLast().offset() + 1;
        }
        return all;
    }

    private static List<Long> crcs(List<Record> records) {
        List<Long> out = new ArrayList<>();
        for (Record r : records) {
            ByteBuffer buf = ByteBuffer.allocate(RecordFormat.sizeOf(r.key(), r.value()));
            RecordFormat.write(buf, r.offset(), r.timestamp(), r.key(), r.value());
            CRC32C crc = new CRC32C();
            crc.update(buf.array(), 0, buf.position());
            out.add(crc.getValue());
        }
        return out;
    }

    private static void awaitLogsEqual(ClusterHarness h, List<Integer> nodes, long expectedEnd) {
        ClusterHarness.await("logs of " + nodes + " reach " + expectedEnd, WAIT, () -> nodes.stream()
                .allMatch(n -> h.node(n).broker().endOffset(TP) == expectedEnd
                        && h.node(n).replicas().highWatermarkOrMinusOne(TP) == expectedEnd));
        try {
            List<Record> first = logOf(h, nodes.get(0));
            for (int n : nodes) {
                List<Record> other = logOf(h, n);
                assertThat(other).as("records of node %d", n).isEqualTo(first);
                assertThat(crcs(other)).as("CRC32C of the encoded records on node %d", n).isEqualTo(crcs(first));
                h.node(n).broker().replicaLog(TP).verify();
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static List<String> valuesBelow(List<FetchedRecord> recs) {
        return recs.stream().map(r -> new String(r.value(), StandardCharsets.UTF_8)).toList();
    }

    private static void await(String what, Supplier<Boolean> cond) {
        ClusterHarness.await(what, WAIT, cond);
    }

    /** Isolates {@code node} from every other node on the Raft links. */
    private static void isolate(ClusterHarness h, int node) {
        for (int other = 0; other < 3; other++) if (other != node) h.links().partition(node, other);
    }

    // ---- tests ----

    @Test
    void recordsReachEveryReplicaWithIdenticalOffsetsTimestampsAndCrcs() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            long end = 0;
            for (int batch = 0; batch < 10; batch++) {
                assertThat(produce(h, leader, recs("v", batch * 20, 20), -1, ProduceRequest.ACKS_ALL)).isEqualTo(end);
                end += 20;
            }
            awaitLogsEqual(h, List.of(0, 1, 2), end);
            assertThat(logOf(h, leader)).hasSize(200);
            assertThat(logOf(h, (leader + 1) % 3).get(77).timestamp()).isEqualTo(1_000_077L);
            // every replica agrees on the epoch boundary
            for (int n = 0; n < 3; n++) {
                assertThat(LeaderEpochCache.open(h.node(n).broker().partitionDir(TP)).entries())
                        .as("epoch cache of node %d", n)
                        .containsExactly(new LeaderEpochCache.EpochEntry(0, 0));
            }
        }
    }

    @Test
    void consumersOnlySeeRecordsBelowTheHighWatermark() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            produce(h, leader, recs("a", 0, 5), -1, ProduceRequest.ACKS_ALL);
            awaitLogsEqual(h, List.of(0, 1, 2), 5);
            for (int n = 0; n < 3; n++) if (n != leader) h.pauseFetch(n, true);
            // acks=1: appended and acknowledged locally, but not replicated, so not visible.
            produce(h, leader, recs("b", 5, 3), -1, ProduceRequest.ACKS_LEADER);
            assertThat(h.node(leader).broker().endOffset(TP)).isEqualTo(8);
            FetchResponse hidden = fetch(h, leader, 0);
            assertThat(hidden.records()).hasSize(5);
            assertThat(hidden.endOffset()).isEqualTo(5);
            assertThat(fetch(h, leader, 5).records()).isEmpty();
            for (int n = 0; n < 3; n++) if (n != leader) h.pauseFetch(n, false);
            await("records visible after replication", () -> {
                try {
                    return fetch(h, leader, 5).records().size() == 3;
                } catch (IOException e) {
                    return false;
                }
            });
            assertThat(fetch(h, leader, 0).endOffset()).isEqualTo(8);
            assertThat(valuesBelow(fetch(h, leader, 5).records())).containsExactly("b5", "b6", "b7");
        }
    }

    @Test
    void acksAllNeedsMinInsyncReplicasAndWaitsForTheHighWatermark() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            produce(h, leader, recs("a", 0, 3), -1, ProduceRequest.ACKS_ALL);
            for (int n = 0; n < 3; n++) if (n != leader) h.pauseFetch(n, true);
            // Until the leader shrinks the ISR, acks=all waits for the HW; once the ISR is just the leader it is refused.
            h.awaitPartition(TP, WAIT, p -> p.isr().size() == 1);
            await("leader knows the small ISR", () -> h.node(leader).replicas().isr(TP).size() == 1);
            assertThat(produceError(h, leader, -1, ProduceRequest.ACKS_ALL)).isEqualTo(ErrorCode.NOT_ENOUGH_REPLICAS);
            // acks=1 is still accepted
            assertThat(produceError(h, leader, -1, ProduceRequest.ACKS_LEADER)).isEqualTo(ErrorCode.NONE);
            for (int n = 0; n < 3; n++) if (n != leader) h.pauseFetch(n, false);
            h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
            await("leader knows the full ISR", () -> h.node(leader).replicas().isr(TP).size() == 3);
            long base = produce(h, leader, recs("c", 100, 2), -1, ProduceRequest.ACKS_ALL);
            assertThat(base).isEqualTo(4); // 3 + the acks=1 record
            // acknowledged means: the high watermark passed it on the leader
            assertThat(h.node(leader).replicas().highWatermarkOrMinusOne(TP)).isGreaterThanOrEqualTo(base + 2);
        }
    }

    @Test
    void aPendingAcksAllProduceIsNotAcknowledgedWhileTheFollowersAreCutOff() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            for (int n = 0; n < 3; n++) if (n != leader) h.pauseFetch(n, true);
            AtomicBoolean acked = new AtomicBoolean();
            CompletableFuture<ErrorCode> result = CompletableFuture.supplyAsync(() -> {
                try {
                    ErrorCode c = produceError(h, leader, -1, ProduceRequest.ACKS_ALL);
                    acked.set(c == ErrorCode.NONE);
                    return c;
                } catch (IOException e) {
                    return ErrorCode.UNKNOWN_SERVER_ERROR;
                }
            });
            // ISR shrinks to the leader after the lag time. The record in flight then has HW == LEO, but the ISR is
            // below min.insync, so it must fail rather than be acknowledged with one copy.
            assertThat(result.get(40, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(ErrorCode.NOT_ENOUGH_REPLICAS);
            assertThat(acked).isFalse();
        }
    }

    @Test
    void aSlowFollowerLeavesTheIsrAndRejoinsAfterItCatchesUp() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            int slow = (leader + 1) % 3;
            int other = (leader + 2) % 3;
            produce(h, leader, recs("a", 0, 10), -1, ProduceRequest.ACKS_ALL);
            h.pauseFetch(slow, true);
            ClusterView.PartitionInfo shrunk = h.awaitPartition(TP, WAIT, p -> p.isr().size() == 2);
            assertThat(shrunk.isr()).containsExactlyInAnyOrder(leader, other);
            assertThat(shrunk.leaderEpoch()).isEqualTo(0); // an ISR change does not change the epoch
            // still available for acks=all with 2 in the ISR
            produce(h, leader, recs("b", 10, 10), -1, ProduceRequest.ACKS_ALL);
            assertThat(h.node(slow).broker().endOffset(TP)).isEqualTo(10);
            h.pauseFetch(slow, false);
            ClusterView.PartitionInfo healed = h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
            assertThat(healed.leader()).isEqualTo(leader);
            awaitLogsEqual(h, List.of(0, 1, 2), 20);
        }
    }

    @Test
    void afterTheLeaderIsKilledTheNewLeaderHasEveryAcknowledgedAcksAllRecord() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            List<String> acked = new ArrayList<>();
            AtomicInteger count = new AtomicInteger();
            AtomicBoolean stop = new AtomicBoolean();
            Thread producer = new Thread(() -> {
                try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(leader), Duration.ofSeconds(30))) {
                    for (int i = 0; !stop.get(); i++) {
                        c.produceBatch(TOPIC, 0, List.of(new ProduceRecord(2_000_000L + i, b("k"), b("v" + i))), -1,
                                ProduceRequest.ACKS_ALL);
                        synchronized (acked) {
                            acked.add("v" + i); // acknowledged: the leader said so
                        }
                        count.incrementAndGet();
                    }
                } catch (IOException | RuntimeException e) {
                    // the leader died: the in-flight request is neither acknowledged nor guaranteed
                }
            }, "producer");
            producer.start();
            await("30 acknowledged records", () -> count.get() >= 30);
            h.kill(leader);
            producer.join(30_000);
            assertThat(producer.isAlive()).isFalse();
            stop.set(true);
            List<String> expected;
            synchronized (acked) {
                expected = List.copyOf(acked);
            }
            ClusterView.PartitionInfo next = h.awaitPartition(TP, WAIT, p -> p.leader() >= 0 && p.leader() != leader);
            await("new leader serves reads up to the acknowledged records", () -> {
                try {
                    return fetch(h, next.leader(), 0).endOffset() >= expected.size();
                } catch (IOException | StreamCoreException e) {
                    return false;
                }
            });
            List<String> seen = new ArrayList<>();
            long off = 0;
            while (seen.size() < expected.size()) {
                FetchResponse r = fetch(h, next.leader(), off);
                assertThat(r.records()).isNotEmpty();
                seen.addAll(valuesBelow(r.records()));
                off = r.records().getLast().offset() + 1;
            }
            assertThat(seen.subList(0, expected.size())).as("no acknowledged acks=all record may be lost").isEqualTo(expected);
            // and the cluster keeps accepting acks=all with the remaining two replicas
            produce(h, next.leader(), recs("after", 0, 1), -1, ProduceRequest.ACKS_ALL);
        }
    }

    /** Takes {@code old} away from the cluster (Raft links cut, followers not fetching from it) and waits for a new leader. */
    private static int depose(ClusterHarness h, int old) {
        isolate(h, old);
        int a = (old + 1) % 3;
        int[] next = {-1};
        ClusterHarness.await("a new leader without node " + old, WAIT, () -> {
            for (int n : new int[] {a, (old + 2) % 3}) {
                ClusterView.PartitionInfo p = h.node(n).view().partition(TOPIC, 0);
                if (p != null && p.leader() >= 0 && p.leader() != old) {
                    next[0] = p.leader();
                    return true;
                }
            }
            return false;
        });
        return next[0];
    }

    @Test
    void aDivergentOldLeaderRejoinsAndTruncatesItsUnreplicatedSuffix() throws Exception {
        try (ClusterHarness h = cluster()) {
            int old = info(h).leader();
            produce(h, old, recs("common", 0, 5), -1, ProduceRequest.ACKS_ALL);
            awaitLogsEqual(h, List.of(0, 1, 2), 5);
            for (int n = 0; n < 3; n++) if (n != old) h.pauseFetch(n, true);
            // The old leader still believes it leads: it accepts acks=1 writes that nobody else gets.
            isolate(h, old);
            produce(h, old, recs("stale", 5, 3), -1, ProduceRequest.ACKS_LEADER);
            assertThat(h.node(old).broker().endOffset(TP)).isEqualTo(8);
            int leader = depose(h, old);
            for (int n = 0; n < 3; n++) if (n != old) h.pauseFetch(n, false);
            long base = produce(h, leader, recs("new", 5, 4), -1, ProduceRequest.ACKS_ALL);
            assertThat(base).isEqualTo(5); // the new leader never saw offsets 5..7 of the old one
            h.links().healAll();
            int newLeader = leader;
            // The deposed leader hears about epoch 1, asks where epoch 0 ended (5), truncates and refetches.
            awaitLogsEqual(h, List.of(0, 1, 2), 9);
            assertThat(valuesBelow(fetch(h, newLeader, 0).records())).doesNotContain("stale5", "stale6", "stale7");
            assertThat(logOf(h, old).stream().map(r -> new String(r.value(), StandardCharsets.UTF_8)))
                    .containsExactly("common0", "common1", "common2", "common3", "common4", "new5", "new6", "new7", "new8");
            assertThat(LeaderEpochCache.open(h.node(old).broker().partitionDir(TP)).entries())
                    .containsExactly(new LeaderEpochCache.EpochEntry(0, 0), new LeaderEpochCache.EpochEntry(1, 5));
            // and it is back in the ISR once caught up
            h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
            assertThat(h.node(old).replicas().failed(TP)).isFalse();
        }
    }

    @Test
    void aDeposedLeaderRejectsStaleProducesAndFailsItsPendingAcksAll() throws Exception {
        try (ClusterHarness h = cluster()) {
            int old = info(h).leader();
            produce(h, old, recs("common", 0, 2), -1, ProduceRequest.ACKS_ALL);
            awaitLogsEqual(h, List.of(0, 1, 2), 2);
            for (int n = 0; n < 3; n++) if (n != old) h.pauseFetch(n, true);
            isolate(h, old);
            // An acks=all request on the cut-off leader waits for a high watermark that cannot move.
            CompletableFuture<ErrorCode> pending = CompletableFuture.supplyAsync(() -> {
                try {
                    return produceError(h, old, 0, ProduceRequest.ACKS_ALL);
                } catch (IOException e) {
                    return ErrorCode.UNKNOWN_SERVER_ERROR;
                }
            });
            int leader = depose(h, old);
            for (int n = 0; n < 3; n++) if (n != old) h.pauseFetch(n, false);
            assertThat(pending.isDone()).as("still waiting while the old leader is cut off").isFalse();
            h.links().healAll();
            // When the old leader learns about the new epoch its pending request fails with NOT_LEADER.
            // (FENCED_LEADER_EPOCH if its own ISR change is rejected first; both mean "not the leader any more".)
            assertThat(pending.get(40, java.util.concurrent.TimeUnit.SECONDS))
                    .isIn(ErrorCode.NOT_LEADER, ErrorCode.FENCED_LEADER_EPOCH);
            int epoch = h.node(leader).view().partition(TOPIC, 0).leaderEpoch();
            assertThat(epoch).isGreaterThan(0);
            await("old leader knows the new epoch", () -> h.node(old).view().partition(TOPIC, 0).leaderEpoch() == epoch);
            // stale or new epoch sent to the old leader: it does not lead
            assertThat(produceError(h, old, 0, ProduceRequest.ACKS_ALL)).isEqualTo(ErrorCode.NOT_LEADER);
            assertThat(produceError(h, old, epoch, ProduceRequest.ACKS_LEADER)).isEqualTo(ErrorCode.NOT_LEADER);
            // the real leader fences a client that still believes in epoch 0
            assertThat(produceError(h, leader, 0, ProduceRequest.ACKS_ALL)).isEqualTo(ErrorCode.FENCED_LEADER_EPOCH);
            assertThat(produce(h, leader, recs("ok", 0, 1), epoch, ProduceRequest.ACKS_ALL)).isEqualTo(2);
        }
    }

    /** A follower whose own disk fails must stop, not treat it as a network error and carry on. */
    @Test
    void aFollowerWhoseLocalAppendFailsIsStoppedAndDoesNotRetry() throws Exception {
        try (ClusterHarness h = cluster()) {
            ClusterView.PartitionInfo p = info(h);
            int follower = (p.leader() + 1) % 3;
            produce(h, p.leader(), recs("a", 0, 5), p.leaderEpoch(), ProduceRequest.ACKS_ALL);
            Log log = h.node(follower).broker().replicaLog(TP);
            ClusterHarness.await("follower has the first records", WAIT, () -> log.endOffset() == 5);

            log.setAppendFailureForTesting(new IOException("injected: No space left on device"));
            produce(h, p.leader(), recs("b", 5, 5), p.leaderEpoch(), ProduceRequest.ACKS_LEADER);

            ClusterHarness.await("follower stopped", WAIT, () -> h.node(follower).replicas().failed(TP));
            assertThat(h.node(follower).replicas().failureReason(TP)).contains("No space left on device");
            // The fault is one-shot: a fetcher that retried would now get further.
            Thread.sleep(1_000);
            assertThat(log.endOffset()).isEqualTo(5);
            assertThat(h.node(follower).replicas().highWatermarkOrMinusOne(TP)).isLessThanOrEqualTo(5);
        }
    }

    @Test
    void aRestartedFollowerReloadsItsHighWatermarkAndEpochsAndCatchesUp() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            int follower = (leader + 1) % 3;
            produce(h, leader, recs("a", 0, 20), -1, ProduceRequest.ACKS_ALL);
            awaitLogsEqual(h, List.of(0, 1, 2), 20);
            Path data = dir.resolve("data-" + follower);
            await("follower checkpoint on disk", () -> {
                try {
                    return new HighWatermarkCheckpoint(data).read().getOrDefault(TP, 0L) == 20L;
                } catch (IOException e) {
                    return false;
                }
            });
            Path partDir = h.node(follower).broker().partitionDir(TP);
            h.kill(follower);
            assertThat(LeaderEpochCache.open(partDir).entries()).containsExactly(new LeaderEpochCache.EpochEntry(0, 0));
            // The cluster goes on without it: acks=all completes once the leader shrinks the ISR to two.
            produce(h, leader, recs("b", 20, 10), -1, ProduceRequest.ACKS_ALL);
            h.start(follower);
            awaitLogsEqual(h, List.of(0, 1, 2), 30);
            assertThat(h.node(follower).replicas().failed(TP)).isFalse();
            h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
        }
    }

    /**
     * The pattern of fault-test seed 1020: a follower is killed, the ISR shrinks without it, and it restarts while its
     * Raft links are still cut; the links heal a moment later. Every other round, its old data port is taken so the
     * harness restarts it on new ports. It must catch up and rejoin the ISR each time.
     */
    @Test
    void aFollowerRestartedWhileItsRaftLinksAreCutCatchesUpAfterTheHeal() throws Exception {
        try (ClusterHarness h = cluster()) {
            int leader = info(h).leader();
            int follower = (leader + 1) % 3;
            int end = 0;
            long[] heals = {30, 0, 30, 1000};
            for (int round = 0; round < heals.length; round++) {
                produce(h, leader, recs("r" + round + "-", end, 10), -1, ProduceRequest.ACKS_ALL);
                end += 10;
                awaitLogsEqual(h, List.of(0, 1, 2), end);
                h.kill(follower);
                produce(h, leader, recs("d" + round + "-", end, 10), -1, ProduceRequest.ACKS_ALL);
                end += 10;
                h.awaitPartition(TP, WAIT, p -> !p.isr().contains(follower));
                for (int other = 0; other < 3; other++) if (other != follower) h.links().partition(follower, other);
                if (round % 2 == 0) {
                    // Force the harness's bind-retry path: the old data port is taken, so it picks new ports.
                    try (java.net.ServerSocket squat = new java.net.ServerSocket(h.dataPort(follower))) {
                        assertThat(squat.isBound()).isTrue();
                        h.start(follower);
                        assertThat(h.dataPort(follower)).isNotEqualTo(squat.getLocalPort());
                    }
                } else {
                    h.start(follower);
                }
                Thread.sleep(heals[round]);
                h.links().healAll();
                awaitLogsEqual(h, List.of(0, 1, 2), end);
                h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
            }
        }
    }

    /**
     * A restarted node replays the metadata log, including states in which it was the only ISR member. Acting on
     * one of those must not move its high watermark over the records it never got replicated: it then has to
     * truncate them, and used to fail-stop with "refusing to truncate ... below the high watermark".
     */
    @Test
    void aRestartedOldLeaderDoesNotCommitItsUnreplicatedSuffixWhileReplayingOldMetadata() throws Exception {
        try (ClusterHarness h = cluster()) {
            int old = info(h).leader();
            int a = (old + 1) % 3;
            int b = (old + 2) % 3;
            h.pauseFetch(a, true);
            h.pauseFetch(b, true);
            h.awaitPartition(TP, WAIT, p -> p.isr().equals(List.of(old))); // the history that gets replayed
            h.pauseFetch(a, false);
            h.pauseFetch(b, false);
            h.awaitPartition(TP, WAIT, p -> p.isr().size() == 3);
            produce(h, old, recs("common-", 0, 5), -1, ProduceRequest.ACKS_ALL);
            awaitLogsEqual(h, List.of(0, 1, 2), 5);

            h.pauseFetch(a, true);
            h.pauseFetch(b, true);
            Thread.sleep(200); // let a fetch that is already in flight finish
            produce(h, old, recs("lost-", 5, 5), -1, ProduceRequest.ACKS_LEADER);
            h.kill(old);
            h.pauseFetch(a, false);
            h.pauseFetch(b, false);
            int next = h.awaitPartition(TP, WAIT, p -> p.leader() >= 0 && p.leader() != old).leader();
            produce(h, next, recs("new-", 5, 3), -1, ProduceRequest.ACKS_ALL);

            // A real crash leaves no shutdown snapshot: the restart replays the metadata log from the beginning.
            deleteSnapshots(h.raftDir(old));
            h.start(old);
            await("node " + old + " rejoins or fails", () -> h.node(old).replicas().failed(TP)
                    || info(h).isr().size() == 3);
            assertThat(h.node(old).replicas().failureReason(TP)).isNull();
            awaitLogsEqual(h, List.of(0, 1, 2), 8);
        }
    }

    private static void deleteSnapshots(Path raftDir) throws IOException {
        try (var files = Files.walk(raftDir)) {
            for (Path p : files.filter(p -> p.getFileName().toString().startsWith("snapshot.")).toList()) Files.delete(p);
        }
    }

    // ---- unit level: restart state of one replica ----

    @Test
    void aReplicaStartsFromTheCheckpointedHighWatermarkClampedToItsLog() throws Exception {
        Path part = dir.resolve("p");
        TopicPartition tp = new TopicPartition("t", 0);
        try (Log log = Log.open(part, LogConfig.defaults())) {
            for (int i = 0; i < 10; i++) log.append(b("k"), b("v" + i));
            LeaderEpochCache epochs = LeaderEpochCache.open(part);
            epochs.assign(0, 0);
            epochs.assign(1, 6);
            epochs.assign(2, 10); // epoch 2 never got a record: nothing to keep
            assertThat(new PartitionReplica(tp, 0, 2, log, epochs, 7).highWatermark()).isEqualTo(7);
            assertThat(new PartitionReplica(tp, 0, 2, log, epochs, 50).highWatermark()).isEqualTo(10);
            assertThat(new PartitionReplica(tp, 0, 2, log, epochs, 0).highWatermark()).isZero();
            assertThat(epochs.entries()).extracting(LeaderEpochCache.EpochEntry::epoch).containsExactly(0, 1);
        }
    }

    @Test
    void aFollowerNeverTruncatesBelowItsHighWatermark() throws Exception {
        Path part = dir.resolve("q");
        TopicPartition tp = new TopicPartition("t", 0);
        try (Log log = Log.open(part, LogConfig.defaults())) {
            for (int i = 0; i < 10; i++) log.append(b("k"), b("v" + i));
            LeaderEpochCache epochs = LeaderEpochCache.open(part);
            epochs.assign(0, 0);
            PartitionReplica r = new PartitionReplica(tp, 0, 2, log, epochs, 6);
            long gen = r.becomeFollower(1, 0, List.of(0, 1, 2), List.of(0, 1, 2));
            assertThatThrownBy(() -> r.truncateFollower(gen, 5)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("high watermark");
            assertThat(log.endOffset()).isEqualTo(10);
            r.truncateFollower(gen, 6);
            assertThat(log.endOffset()).isEqualTo(6);
        }
    }
}
