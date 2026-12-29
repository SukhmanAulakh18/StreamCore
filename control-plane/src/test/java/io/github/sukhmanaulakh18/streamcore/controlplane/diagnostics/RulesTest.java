package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.dlq;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.group;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.groups;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.offsets;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.partition;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.still;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.topic;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.topics;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Evidence;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Finding.Severity;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RulesTest {

    private static final Thresholds T = Thresholds.DEFAULTS;

    private static List<Finding> run(Rule rule, DiagnosticSnapshot s) {
        return rule.evaluate(s, T);
    }

    @Test
    void aHealthyClusterHasNoFindings() {
        DiagnosticSnapshot s = Snapshots.of(
                List.of(topic("orders", partition(0, 1000, 1100), partition(1, 1000, 1100)), dlq("orders.dlq", partition(0, 0, 0))),
                List.of(group("g", "STABLE", 1, offsets(0, 1000, 1095, 1000, 1100, "m"),
                        offsets(1, 1000, 1100, 1000, 1100, "m"))));
        assertThat(Rules.evaluate(s, T)).isEmpty();
    }

    @Test
    void offlinePartitions() {
        DiagnosticSnapshot s = topics(topic("orders", partition(0, 1, List.of(1, 2, 3)), partition(1, null, List.of())));
        assertThat(run(Rules.OFFLINE_PARTITIONS, s)).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.CRITICAL);
            assertThat(f.evidence()).containsExactly(
                    new Evidence("partition", "orders", 1, null, "leader", "none", "a leader is required"));
        });
        assertThat(run(Rules.OFFLINE_PARTITIONS, topics(still("orders", 10, 10)))).isEmpty();
        // A leaderless partition is offline, not also under-replicated.
        assertThat(run(Rules.UNDER_REPLICATED, s)).isEmpty();
    }

    @Test
    void underReplicatedPartitions() {
        DiagnosticSnapshot s = topics(topic("orders", partition(0, 1, List.of(1, 2))));
        assertThat(run(Rules.UNDER_REPLICATED, s)).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.WARNING);
            assertThat(f.evidence()).containsExactly(
                    new Evidence("partition", "orders", 0, null, "isr-size", "2", "replicas = 3"));
        });
        assertThat(run(Rules.UNDER_REPLICATED, topics(topic("orders", partition(0, 1, List.of(1, 2, 3)))))).isEmpty();
    }

    @Test
    void skewByGrowthAtTheRatioBoundary() {
        // Growth 300, 0, 0: mean 100, ratio 3.0.
        DiagnosticSnapshot s = topics(topic("orders", partition(0, 500, 800), partition(1, 500, 500),
                partition(2, 500, 500)));
        assertThat(run(Rules.PARTITION_SKEW, s)).singleElement().satisfies(f -> assertThat(f.evidence())
                .containsExactly(new Evidence("partition", "orders", 0, null, "growth-over-mean",
                        "3.00 (300 vs mean 100.00)", ">= 3.0")));
        // Growth 290, 10, 0: ratio 2.9.
        assertThat(run(Rules.PARTITION_SKEW, topics(topic("orders", partition(0, 500, 790), partition(1, 500, 510),
                partition(2, 500, 500))))).isEmpty();
    }

    @Test
    void aFewNewMessagesOnAnEvenTopicAreNotSkew() {
        // Regression: one message in the window made growth 1, 0, 0 (ratio 3.0) and raised a warning. Growth below
        // skewMinGrowth is ignored and the even end offsets are judged instead.
        assertThat(run(Rules.PARTITION_SKEW, topics(topic("orders", partition(0, 500, 501), partition(1, 500, 500),
                partition(2, 500, 500))))).isEmpty();
        assertThat(run(Rules.PARTITION_SKEW, topics(topic("orders", partition(0, 500, 599), partition(1, 500, 500),
                partition(2, 500, 500))))).isEmpty();
    }

    @Test
    void thresholdsRejectAZeroSkewMinGrowth() {
        assertThatThrownBy(() -> new Thresholds(1000, 3.0, 100, 1000, 0, 0.05, 30, 0.2, 60)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void skewByEndOffsetWhenNothingGrew() {
        assertThat(run(Rules.PARTITION_SKEW, topics(still("orders", 1000, 0, 0, 0))))
                .singleElement().satisfies(f -> assertThat(f.evidence().get(0).metric()).isEqualTo("end-offset-over-mean"));
        assertThat(run(Rules.PARTITION_SKEW, topics(still("orders", 300, 300, 400)))).isEmpty();
        // Below skewMinMessages, and with a single partition, nothing is judged.
        assertThat(run(Rules.PARTITION_SKEW, topics(still("orders", 999, 0, 0, 0)))).isEmpty();
        assertThat(run(Rules.PARTITION_SKEW, topics(still("orders", 100_000)))).isEmpty();
    }

    @Test
    void lagGrowingNeedsBothGrowthAndSize() {
        assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(group("g", "STABLE", 1, offsets(0, 0, 0, 900, 1000, "m")))))
                .singleElement().satisfies(f -> assertThat(f.evidence()).extracting(Evidence::metric, Evidence::value)
                        .containsExactlyInAnyOrder(
                                org.assertj.core.groups.Tuple.tuple("lag-growth-share-of-produced", "1.00 (100 of 100 produced)"),
                                org.assertj.core.groups.Tuple.tuple("total-lag-first", "900"),
                                org.assertj.core.groups.Tuple.tuple("total-lag-growth", "100"),
                                org.assertj.core.groups.Tuple.tuple("total-lag-second", "1000")));
        // growth 99 at a small share of the traffic; lag 999; large but shrinking
        for (GroupPart g : List.of(group("g", "STABLE", 1, offsets(0, 0, 501, 1000, 1600, "m")),
                group("g", "STABLE", 1, offsets(0, 0, 0, 800, 999, "m")),
                group("g", "STABLE", 1, offsets(0, 0, 4000, 9000, 9000, "m")))) {
            assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(g))).isEmpty();
        }
    }

    @Test
    void aSmallLagRiseOnABusyTopicIsNotLagGrowth() {
        // Regression (eval case healthy-busy-balanced): lag rose 2520 -> 2730 while 54,200 messages arrived. The group
        // kept up with over 99% of the traffic, so it is not falling behind.
        GroupPart busy = group("g", "STABLE", 1, offsets(0, 10_000, 64_000, 12_520, 66_730, "m"));
        assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(busy))).isEmpty();
        // The same rise with little traffic is lag growth.
        GroupPart quiet = group("g", "STABLE", 1, offsets(0, 10_000, 10_000, 12_520, 12_730, "m"));
        assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(quiet))).singleElement();
    }

    @Test
    void slowGrowthCountsWhenItIsALargeShareOfTheTrafficAndMinutesAreWaiting() {
        // The demo stack in a 15 s window: 150 records arrive, 100 are committed, over 2000 wait.
        GroupPart slow = group("g", "STABLE", 1, offsets(0, 0, 100, 2314, 2464, "m"));
        assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(slow))).singleElement()
                .satisfies(f -> assertThat(f.evidence()).extracting(Evidence::metric, Evidence::value).contains(
                        org.assertj.core.groups.Tuple.tuple("lag-in-seconds-of-traffic", "78.80"),
                        org.assertj.core.groups.Tuple.tuple("total-lag-growth", "50")));
        // Each condition on its own (the window here is 5 s): growth 29 (below 30); share 0.19; 51 s of traffic
        // waiting; lag below 1000.
        for (GroupPart g : List.of(group("g", "STABLE", 1, offsets(0, 0, 0, 2000, 2029, "m")),
                group("g", "STABLE", 1, offsets(0, 0, 162, 5000, 5200, "m")),
                group("g", "STABLE", 1, offsets(0, 0, 150, 2000, 2200, "m")),
                group("g", "STABLE", 1, offsets(0, 0, 20, 900, 970, "m")))) {
            assertThat(run(Rules.CONSUMER_LAG_GROWING, groups(g))).isEmpty();
        }
    }

    @Test
    void stuckConsumer() {
        DiagnosticSnapshot s = groups(group("g", "STABLE", 1, offsets(0, 50, 50, 60, 70, "m"),
                offsets(1, 60, 60, 60, 60, "m")));
        assertThat(run(Rules.STUCK_CONSUMER, s)).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.CRITICAL);
            assertThat(f.evidence()).singleElement().satisfies(e -> {
                assertThat(e.partition()).isZero();
                assertThat(e.value()).isEqualTo("20 (committed 50 unchanged, end 60 -> 70)");
            });
        });
        // No members; no new messages; no lag.
        for (GroupPart g : List.of(group("g", "EMPTY", 0, offsets(0, 50, 50, 60, 70, null)),
                group("g", "STABLE", 1, offsets(0, 50, 50, 70, 70, "m")),
                group("g", "STABLE", 1, offsets(0, 80, 80, 60, 70, "m")))) {
            assertThat(run(Rules.STUCK_CONSUMER, groups(g))).isEmpty();
        }
    }

    @Test
    void aGroupThatCommitsElsewhereIsStalledNotStuck() {
        // Regression: a slow consumer that still commits on partition 1 was reported as critical. One partition
        // without commit progress is a warning when the group progressed on another.
        DiagnosticSnapshot s = groups(group("g", "STABLE", 1, offsets(0, 50, 50, 60, 70, "m"),
                offsets(1, 50, 60, 60, 70, "m")));
        assertThat(run(Rules.STUCK_CONSUMER, s)).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.WARNING);
            assertThat(f.title()).isEqualTo("Group g is stalled on 1 partition(s)");
            assertThat(f.evidence()).singleElement().satisfies(e -> assertThat(e.partition()).isZero());
        });
    }

    @Test
    void aSlowConsumerThatDidNotReachEveryPartitionInTheWindowIsNotStalled() {
        // Regression, the demo stack's fulfillment group: one member, batches of 50 and a pause, so in one window its
        // commits move on two partitions of six while the other four keep their backlog.
        DiagnosticSnapshot s = groups(group("fulfillment", "STABLE", 1,
                offsets(0, 272, 272, 483, 505, "m"), offsets(1, 244, 244, 459, 489, "m"),
                offsets(2, 248, 248, 440, 462, "m"), offsets(3, 247, 247, 441, 466, "m"),
                offsets(4, 220, 270, 450, 476, "m"), offsets(5, 230, 280, 455, 480, "m")));
        assertThat(run(Rules.STUCK_CONSUMER, s)).isEmpty();
    }

    @Test
    void anotherMembersBacklogDoesNotExcuseAStalledPartition() {
        DiagnosticSnapshot s = groups(group("g", "STABLE", 2, offsets(0, 50, 50, 60, 70, "a"),
                offsets(1, 69, 79, 70, 80, "a"), offsets(2, 100, 150, 900, 910, "b")));
        assertThat(run(Rules.STUCK_CONSUMER, s)).singleElement()
                .satisfies(f -> assertThat(f.evidence()).singleElement());
    }

    @Test
    void lagWithoutMembers() {
        assertThat(run(Rules.LAG_WITHOUT_MEMBERS, groups(group("g", "EMPTY", 0, offsets(0, 4, 4, 10, 10, null)))))
                .singleElement().satisfies(f -> assertThat(f.evidence()).contains(
                        new Evidence("group", null, null, "g", "total-lag", "6", "> 0"),
                        new Evidence("group-partition", "orders", 0, "g", "lag", "6", "> 0")));
        assertThat(run(Rules.LAG_WITHOUT_MEMBERS, groups(group("g", "EMPTY", 0, offsets(0, 10, 10, 10, 10, null)))))
                .isEmpty();
        assertThat(run(Rules.LAG_WITHOUT_MEMBERS, groups(group("g", "STABLE", 1, offsets(0, 4, 4, 10, 10, "m")))))
                .isEmpty();
    }

    @Test
    void rebalancingOnlyWhenItLasts() {
        GroupPart both = new GroupPart("g", "PREPARING_REBALANCE", "COMPLETING_REBALANCE", 2, List.of());
        GroupPart once = new GroupPart("g", "PREPARING_REBALANCE", "STABLE", 2, List.of());
        assertThat(run(Rules.REBALANCING_GROUP, groups(both))).hasSize(1);
        assertThat(run(Rules.REBALANCING_GROUP, groups(once))).isEmpty();
        assertThat(run(Rules.REBALANCING_GROUP, groups(group("g", "STABLE", 2)))).isEmpty();
    }

    @Test
    void unassignedPartitions() {
        assertThat(run(Rules.UNASSIGNED_PARTITIONS, groups(group("g", "STABLE", 1, offsets(0, 1, 1, 1, 1, "m"),
                offsets(1, 1, 1, 1, 1, null))))).singleElement()
                .satisfies(f -> assertThat(f.evidence()).extracting(Evidence::partition).containsExactly(1));
        assertThat(run(Rules.UNASSIGNED_PARTITIONS, groups(group("g", "EMPTY", 0, offsets(0, 1, 1, 1, 1, null)))))
                .isEmpty();
        assertThat(run(Rules.UNASSIGNED_PARTITIONS, groups(group("g", "STABLE", 1, offsets(0, 1, 1, 1, 1, "m")))))
                .isEmpty();
    }

    @Test
    void dlqInflowAndBacklog() {
        assertThat(run(Rules.DLQ_INFLOW, topics(dlq("orders.dlq", partition(0, 10, 20))))).singleElement()
                .satisfies(f -> {
                    assertThat(f.severity()).isEqualTo(Severity.WARNING);
                    assertThat(f.evidence()).extracting(Evidence::value).containsExactly("10", "2.00");
                });
        assertThat(run(Rules.DLQ_INFLOW, topics(dlq("orders.dlq", partition(0, 10, 10))))).singleElement()
                .satisfies(f -> assertThat(f.severity()).isEqualTo(Severity.INFO));
        assertThat(run(Rules.DLQ_INFLOW, topics(dlq("orders.dlq", partition(0, 0, 0))))).isEmpty();
        assertThat(run(Rules.DLQ_INFLOW, topics(topic("orders", partition(0, 10, 20))))).isEmpty();
    }

    /** One failure every 20 seconds often adds nothing in a 15-second window; the recent count still shows it. */
    @Test
    void aSlowlyGrowingDeadLetterQueueIsStillReceiving() {
        TopicPart slow = new TopicPart("orders.dlq", false, true, List.of(partition(0, 21, 21)),
                new DiagnosticSnapshot.Recent(300, 15));
        assertThat(run(Rules.DLQ_INFLOW, topics(slow))).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.WARNING);
            assertThat(f.title()).isEqualTo("Dead letter queue orders.dlq is receiving messages");
            assertThat(f.evidence()).extracting(Evidence::metric, Evidence::value)
                    .containsExactly(tuple("records-last-5-minutes", "15"));
        });
        TopicPart quiet = new TopicPart("orders.dlq", false, true, List.of(partition(0, 21, 21)),
                new DiagnosticSnapshot.Recent(300, 0));
        assertThat(run(Rules.DLQ_INFLOW, topics(quiet))).singleElement()
                .satisfies(f -> assertThat(f.severity()).isEqualTo(Severity.INFO));
    }

    @Test
    void findingsAreOrderedBySeverityRuleAndReference() {
        DiagnosticSnapshot s = Snapshots.of(
                List.of(topic("b", partition(0, 1, List.of(1))), topic("a", partition(0, 1, List.of(1))),
                        // Its only replica is on broker 4, which no other topic uses, so it explains nothing (ADR-0030).
                        topic("z", new PartitionPart(0, null, List.of(4), List.of(), 0, -1, -1))),
                List.of(group("g", "EMPTY", 0, offsets(0, 0, 0, 1, 1, null))));
        assertThat(Rules.evaluate(s, T)).extracting(Finding::ruleId).containsExactly("offline-partitions",
                "lag-without-members", "under-replicated-partitions", "under-replicated-partitions");
        assertThat(Rules.evaluate(s, T)).filteredOn(f -> f.ruleId().startsWith("under"))
                .extracting(f -> f.evidence().get(0).topic()).containsExactly("a", "b");
    }

    @Test
    void everyRulesFindingLinksItsOwnRunbookSection() {
        List<DiagnosticSnapshot> snapshots = List.of(
                Snapshots.of(List.of(topic("a", partition(0, null, List.of())), topic("b", partition(0, 1, List.of(1))),
                        still("skewed", 1000, 0, 0, 0), dlq("orders.dlq", partition(0, 10, 20))), List.of()),
                groups(group("lag", "STABLE", 1, offsets(0, 0, 0, 900, 1000, "m"))),
                groups(group("stuck", "STABLE", 1, offsets(0, 50, 50, 60, 70, "m"))),
                groups(group("empty", "EMPTY", 0, offsets(0, 4, 4, 10, 10, null))),
                groups(new GroupPart("churn", "PREPARING_REBALANCE", "COMPLETING_REBALANCE", 2, List.of())),
                groups(group("orphan", "STABLE", 1, offsets(0, 1, 1, 1, 1, null))));

        Map<String, String> linked = new java.util.TreeMap<>();
        snapshots.forEach(s -> Rules.evaluate(s, T).forEach(f -> linked.put(f.ruleId(), f.runbook())));

        assertThat(linked).containsExactlyInAnyOrderEntriesOf(Map.of(
                "offline-partitions", "offline-partitions",
                "under-replicated-partitions", "under-replicated-partitions",
                "partition-skew", "partition-skew",
                "consumer-lag-growing", "consumer-lag-growing",
                "stuck-consumer", "stuck-consumer",
                "lag-without-members", "lag-without-members",
                "rebalancing", "rebalancing",
                "unassigned-partitions", "unassigned-partitions",
                "dlq-inflow", "dlq-inflow"));
    }

    @Test
    void thresholdsAreValidated() {
        assertThatThrownBy(() -> new Thresholds(1, 1.0, 1, 1, 1, 0.05, 30, 0.2, 60)).isInstanceOf(IllegalArgumentException.class);
    }
}
