package io.github.sukhmanaulakh18.streamcore.engine.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.sukhmanaulakh18.streamcore.engine.broker.TopicPartition;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreClient;
import io.github.sukhmanaulakh18.streamcore.engine.client.StreamCoreException;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ErrorCode;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.MetadataResponse;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.ProduceRecord;
import io.github.sukhmanaulakh18.streamcore.engine.protocol.TopicMetadata;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Cluster behaviour with real Ratis servers in one JVM. Timeouts are short (session 1.5 s); every wait has a deadline. */
@Timeout(120)
class ClusterTest {
    private static final Duration SESSION = Duration.ofMillis(1500);
    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir Path dir;

    private ClusterHarness cluster(int n, int snapshotThreshold) throws IOException {
        ClusterHarness h = new ClusterHarness(dir, n, SESSION, snapshotThreshold);
        h.awaitController(WAIT);
        h.awaitRegistered(n, WAIT);
        return h;
    }

    private static void createTopic(ClusterHarness h, int via, String topic, int partitions) {
        ClusterHarness.await("topic " + topic + " created via node " + via, WAIT, () -> {
            try {
                h.node(via).createTopic(topic, partitions);
                return true;
            } catch (IOException e) {
                return false;
            }
        });
    }

    private static boolean everyCacheHas(ClusterHarness h, String topic, int partitions) {
        return h.running().stream().allMatch(n -> {
            ClusterView.TopicInfo t = n.view().topics().get(topic);
            return t != null && t.partitions().size() == partitions;
        });
    }

    @Test
    void threeNodesFormAndATopicCreatedViaAnyNodeReachesEveryCache() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            assertThat(h.controllerId()).isBetween(0, 2);
            createTopic(h, 1, "orders", 3);
            ClusterHarness.await("topic in every cache", WAIT, () -> everyCacheHas(h, "orders", 3));
            ClusterView.TopicInfo t = h.node(0).view().topics().get("orders");
            assertThat(t.replicationFactor()).isEqualTo(3);
            for (ClusterView.PartitionInfo p : t.partitions()) {
                assertThat(p.replicas()).containsExactlyInAnyOrder(0, 1, 2);
                assertThat(p.leader()).isEqualTo(p.replicas().get(0));
                assertThat(p.isr()).isEqualTo(p.replicas());
            }
            // all three caches agree exactly
            assertThat(h.node(1).view()).isEqualTo(h.node(0).view());
            assertThat(h.node(2).view()).isEqualTo(h.node(0).view());
            // a second topic through a different node, over the wire
            try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(2), Duration.ofSeconds(5))) {
                c.createTopic("events", 2);
                assertThatThrownBy(() -> c.createTopic("events", 2))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.TOPIC_EXISTS));
            }
            ClusterHarness.await("events in every cache", WAIT, () -> everyCacheHas(h, "events", 2));
        }
    }

    @Test
    void killingTheControllerElectsAnotherAndTheClusterKeepsWorking() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            createTopic(h, 0, "a", 3);
            int old = h.controllerId();
            h.kill(old);
            ClusterHarness.await("a new controller", WAIT, () -> h.controllerId() >= 0 && h.controllerId() != old);
            int survivor = h.running().get(0).nodeId();
            createTopic(h, survivor, "b", 2);
            ClusterHarness.await("b in remaining caches", WAIT, () -> everyCacheHas(h, "b", 2));
            // partitions the dead controller led are taken over once the new controller's grace period passes
            for (int p = 0; p < 3; p++) {
                ClusterView.PartitionInfo info = h.awaitPartition(new TopicPartition("a", p), WAIT, i -> i.leader() != old);
                assertThat(info.leader()).isNotEqualTo(old).isGreaterThanOrEqualTo(0);
            }
        }
    }

    @Test
    void killingAPartitionLeaderElectsAnIsrMemberWithTheNextEpoch() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            createTopic(h, 0, "t", 3);
            ClusterHarness.await("topic everywhere", WAIT, () -> everyCacheHas(h, "t", 3));
            TopicPartition tp = new TopicPartition("t", 0);
            ClusterView.PartitionInfo before = h.awaitLeader(tp, WAIT);
            long killedAt = System.nanoTime();
            h.kill(before.leader());
            ClusterView.PartitionInfo after = h.awaitPartition(tp, WAIT, p -> p.leader() >= 0 && p.leader() != before.leader());
            assertThat(after.leaderEpoch()).isEqualTo(before.leaderEpoch() + 1);
            assertThat(before.isr()).contains(after.leader());
            assertThat(after.isr()).doesNotContain(before.leader()).contains(after.leader());
            assertThat(Duration.ofNanos(System.nanoTime() - killedAt)).as("not before the session timeout").isGreaterThan(SESSION.dividedBy(2));
            // every surviving cache converges on the same view
            ClusterHarness.await("caches converge", WAIT, () -> h.running().stream().allMatch(n -> n.view().partition("t", 0).equals(after)));
        }
    }

    @Test
    void killingEveryIsrMemberLeavesNoLeaderUntilOneReturns() throws Exception {
        try (ClusterHarness h = cluster(5, 1000)) {
            int survivor = 4;
            ClusterHarness.await("topic with rf 2", WAIT, () -> {
                try {
                    h.node(survivor).createTopic("t", 1, 2);
                    return true;
                } catch (IOException e) {
                    return false;
                }
            });
            TopicPartition tp = new TopicPartition("t", 0);
            ClusterView.PartitionInfo before = h.awaitLeader(tp, WAIT);
            assertThat(before.isr()).hasSize(2);
            List<Integer> replicas = before.replicas();
            int keep = Stream.of(0, 1, 2, 3, 4).filter(i -> !replicas.contains(i)).findFirst().orElseThrow();
            for (int r : replicas) h.kill(r);
            ClusterView.PartitionInfo none = h.awaitPartition(tp, WAIT, p -> p.leader() == -1);
            assertThat(none.leaderEpoch()).isGreaterThan(before.leaderEpoch());

            // over the wire the topic reports LEADER_NOT_AVAILABLE with leader -1
            ClusterHarness.await("cache shows no leader", WAIT, () -> h.node(keep).view().partition("t", 0).leader() == -1);
            try (StreamCoreClient c = StreamCoreClient.connect("127.0.0.1", h.dataPort(keep), Duration.ofSeconds(5))) {
                MetadataResponse m = c.metadata(List.of("t"));
                TopicMetadata tm = m.topics().get(0);
                assertThat(tm.errorCode()).isEqualTo(ErrorCode.LEADER_NOT_AVAILABLE.code());
                assertThat(tm.partitions().get(0).leaderId()).isEqualTo(-1);
                assertThatThrownBy(() -> c.produce("t", 0, null, new byte[] {1}))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.LEADER_NOT_AVAILABLE));
            }

            // an ISR member comes back: it is elected (the ISR was kept), epoch moves on
            int back = replicas.get(1);
            h.start(back);
            ClusterView.PartitionInfo recovered = h.awaitPartition(tp, WAIT, p -> p.leader() == back);
            assertThat(recovered.leaderEpoch()).isGreaterThan(none.leaderEpoch());
        }
    }

    @Test
    void staleElectLeaderAndChangeIsrAreRejectedThroughRaft() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            h.pauseIsrMaintenance(); // this test drives ChangeIsr by hand; a leader would re-expand the ISR at once
            createTopic(h, 0, "t", 1);
            ClusterView.PartitionInfo p = h.awaitLeader(new TopicPartition("t", 0), WAIT);
            ControllerClient c = h.node(0).controllerClient();
            int other = p.replicas().get(1);
            assertThat(c.send(new Command.ElectLeader("t", 0, other, 99)).accepted()).isFalse();
            assertThat(c.send(new Command.ChangeIsr("t", 0, List.of(p.leader()), 99, p.leader())).accepted()).isFalse();
            assertThat(c.send(new Command.ChangeIsr("t", 0, List.of(p.leader()), 0, other)).accepted()).isFalse();
            assertThat(c.send(new Command.ChangeIsr("t", 0, List.of(p.leader()), 0, p.leader())).accepted()).isTrue();
            ClusterHarness.await("isr shrunk everywhere", WAIT,
                    () -> h.running().stream().allMatch(n -> n.view().partition("t", 0).isr().equals(List.of(p.leader()))));
            // after a real election the old epoch no longer works
            assertThat(c.send(new Command.ElectLeader("t", 0, -1, 0)).accepted()).isTrue();
            assertThat(c.send(new Command.ElectLeader("t", 0, p.leader(), 0)).accepted()).isFalse();
        }
    }

    @Test
    void controllerStateSurvivesAFullRestartFromSnapshots() throws Exception {
        List<String> topics = List.of("s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7");
        ClusterView before;
        try (ClusterHarness h = cluster(3, 5)) {
            for (String t : topics) createTopic(h, 0, t, 2);
            ClusterHarness.await("all topics everywhere", WAIT, () -> topics.stream().allMatch(t -> everyCacheHas(h, t, 2)));
            for (int i = 0; i < 3; i++) {
                int id = i;
                ClusterHarness.await("snapshot file on node " + id, WAIT, () -> hasSnapshot(h.raftDir(id)));
            }
            before = h.node(0).view();
            for (int i = 0; i < 3; i++) h.kill(i);
            for (int i = 0; i < 3; i++) h.start(i);
            h.awaitController(WAIT);
            ClusterHarness.await("state restored on every node", WAIT, () -> h.running().stream().allMatch(n -> n.view().topics().size() >= topics.size()));
            for (ClusterNode n : h.running()) {
                assertThat(n.view().topics()).isEqualTo(before.topics());
                assertThat(n.restoredSnapshotIndex()).as("restored from a snapshot, not only log replay").isGreaterThan(0);
            }
            // and the restarted cluster still takes commands
            createTopic(h, 1, "after", 1);
        }
    }

    private static boolean hasSnapshot(Path raftDir) {
        try (Stream<Path> s = Files.walk(raftDir)) {
            return s.anyMatch(p -> p.getFileName().toString().startsWith("snapshot.") && !p.getFileName().toString().endsWith(".md5"));
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void aNodePartitionedFromTheControllerIsTreatedAsDeadAfterTheSessionTimeout() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            createTopic(h, 0, "t", 3);
            ClusterHarness.await("topic everywhere", WAIT, () -> everyCacheHas(h, "t", 3));
            int controller = h.controllerId();
            int victim = (controller + 1) % 3;
            TopicPartition led = null;
            for (int p = 0; p < 3 && led == null; p++) {
                if (h.node(controller).view().partition("t", p).leader() == victim) led = new TopicPartition("t", p);
            }
            assertThat(led).as("a partition led by the victim").isNotNull();
            ClusterView.PartitionInfo before = h.awaitLeader(led, WAIT);

            h.links().partition(controller, victim); // the node itself keeps running
            ClusterView.PartitionInfo after = h.awaitPartition(led, WAIT, p -> p.leader() != victim);
            assertThat(after.leader()).isGreaterThanOrEqualTo(0).isNotEqualTo(victim);
            assertThat(after.leaderEpoch()).isEqualTo(before.leaderEpoch() + 1);
            assertThat(after.isr()).doesNotContain(victim);
            assertThat(h.isRunning(victim)).isTrue();
        }
    }

    @Test
    void metadataNotLeaderAndFencingOverTheWire() throws Exception {
        try (ClusterHarness h = cluster(3, 1000)) {
            createTopic(h, 0, "w", 3);
            ClusterHarness.await("topic everywhere", WAIT, () -> everyCacheHas(h, "w", 3));
            ClusterView view = h.node(0).view();
            ClusterView.PartitionInfo info = view.partition("w", 0);
            int leader = info.leader();
            int follower = info.replicas().stream().filter(r -> r != leader).findFirst().orElseThrow();
            byte[] value = "hello".getBytes(StandardCharsets.UTF_8);

            try (StreamCoreClient any = StreamCoreClient.connect("127.0.0.1", h.dataPort(follower), Duration.ofSeconds(5));
                 StreamCoreClient lead = StreamCoreClient.connect("127.0.0.1", h.dataPort(leader), Duration.ofSeconds(5))) {
                TopicMetadata tm = any.metadata(List.of("w")).topics().get(0);
                assertThat(tm.errorCode()).isZero();
                assertThat(tm.partitions().get(0).leaderId()).isEqualTo(leader);
                assertThat(tm.partitions().get(0).leaderEpoch()).isEqualTo(info.leaderEpoch());
                assertThat(any.metadata(List.of()).topics()).extracting(TopicMetadata::topic).contains("w");

                assertThatThrownBy(() -> any.produce("w", 0, null, value))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_LEADER));
                assertThatThrownBy(() -> any.fetch("w", 0, 0, 1024))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_LEADER));

                // epoch -1 (unknown) and the right epoch are accepted; a wrong one is fenced
                ClusterHarness.await("leader hosts the local log", WAIT, () -> {
                    try {
                        lead.produce("w", 0, null, value);
                        return true;
                    } catch (StreamCoreException | IOException e) {
                        return false;
                    }
                });
                lead.produceBatch("w", 0, List.of(new ProduceRecord(1L, null, value)), info.leaderEpoch(), (short) 1);
                // consumers only see records below the high watermark, which follows replication
                ClusterHarness.await("both records below the high watermark", WAIT, () -> {
                    try {
                        return lead.fetch("w", 0, 0, 1024, info.leaderEpoch()).records().size() == 2;
                    } catch (StreamCoreException | IOException e) {
                        return false;
                    }
                });
                assertThatThrownBy(() -> lead.produceBatch("w", 0, List.of(new ProduceRecord(1L, null, value)), info.leaderEpoch() + 1, (short) 1))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FENCED_LEADER_EPOCH));
                assertThatThrownBy(() -> lead.fetch("w", 0, 0, 1024, info.leaderEpoch() + 1))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FENCED_LEADER_EPOCH));
                assertThat(lead.fetch("w", 0, 0, 1024, info.leaderEpoch()).records()).hasSize(2);
                assertThatThrownBy(() -> lead.produce("nope", 0, null, value))
                        .isInstanceOfSatisfying(StreamCoreException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.UNKNOWN_TOPIC));
            }
            // a node keeps local logs only for partitions it replicates: rf 1 topic exists on one node only
            h.node(0).createTopic("solo", 2, 1);
            ClusterHarness.await("solo everywhere", WAIT, () -> everyCacheHas(h, "solo", 2));
            ClusterHarness.await("solo logs only on replicas", WAIT, () -> {
                for (ClusterNode n : h.running()) {
                    boolean replica = false;
                    for (ClusterView.PartitionInfo p : n.view().topics().get("solo").partitions()) replica |= p.replicas().contains(n.nodeId());
                    if (n.broker().hasTopic("solo") != replica) return false;
                }
                return true;
            });
        }
    }
}
