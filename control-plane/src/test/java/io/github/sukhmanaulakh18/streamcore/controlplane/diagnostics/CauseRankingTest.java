package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.dlq;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.group;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.partition;
import static io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.Snapshots.topic;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** ADR-0030. A finding is written here as {@code rule < cause rule}, or just the rule when nothing explains it. */
class CauseRankingTest {

    /** Partition {@code id} of orders, produced from {@code end1} to {@code end2} and committed as given. */
    private static GroupPartition read(int id, long committed1, long committed2, long end1, long end2) {
        return Snapshots.offsets(id, committed1, committed2, end1, end2, "m");
    }

    /** A topic whose partitions have the end offsets the group partitions claim. */
    private static TopicPart orders(GroupPartition... partitions) {
        return topic("orders", IntStream.range(0, partitions.length)
                .mapToObj(i -> partition(i, partitions[i].endOffset1(), partitions[i].endOffset2()))
                .toArray(PartitionPart[]::new));
    }

    private static List<String> ranked(List<TopicPart> topics, GroupPart... groups) {
        return Rules.evaluate(Snapshots.of(topics, List.of(groups)), Thresholds.DEFAULTS).stream()
                .map(f -> f.explainedBy() == null ? f.ruleId() : f.ruleId() + " < " + f.explainedBy().ruleId())
                .toList();
    }

    @Test
    void anEmptyGroupExplainsItsOwnLagOnly() {
        GroupPartition p = read(0, 0, 0, 2000, 4000);

        assertThat(ranked(List.of(orders(p)), group("a", "EMPTY", 0, p)))
                .containsExactly("lag-without-members", "consumer-lag-growing < lag-without-members");
        // Another group having no members says nothing about this one's lag: rule-id order, no link.
        assertThat(ranked(List.of(orders(p)), group("a", "EMPTY", 0, read(0, 100, 100, 4000, 4000)),
                group("b", "STABLE", 1, read(0, 0, 500, 2000, 4000))))
                .containsExactly("consumer-lag-growing", "lag-without-members");
    }

    @Test
    void aWarningThatCausesACriticalFindingRanksAsCritical() {
        GroupPartition p = read(0, 0, 0, 2000, 4000);

        // The stall is critical, so its cause comes first although a rebalance alone is only a warning.
        assertThat(ranked(List.of(orders(p)), group("g", "PREPARING_REBALANCE", 2, p))).containsExactly("rebalancing",
                "stuck-consumer < rebalancing", "consumer-lag-growing < rebalancing");
        // And before an unrelated warning, which would sort ahead of a rebalance on its own.
        assertThat(ranked(List.of(orders(p), dlq("payments.dlq", partition(0, 0, 3))),
                group("g", "PREPARING_REBALANCE", 2, p))).containsExactly("rebalancing",
                "stuck-consumer < rebalancing", "consumer-lag-growing < rebalancing", "dlq-inflow");
    }

    @Test
    void unrelatedFindingsKeepTheirSeverityOrder() {
        GroupPartition p = read(0, 0, 0, 10, 20);
        List<TopicPart> topics = List.of(orders(p), topic("a", partition(0, 1, List.of(1))));

        // The rebalance belongs to another group, so it neither explains the stall nor moves up.
        assertThat(ranked(topics, group("g", "STABLE", 1, p),
                new GroupPart("other", "PREPARING_REBALANCE", "PREPARING_REBALANCE", 1, List.of())))
                .containsExactly("stuck-consumer", "rebalancing", "under-replicated-partitions");
    }

    @Test
    void aStallExplainsLagOnlyWhenTheLagNeedsIt() {
        GroupPartition stalled = read(0, 0, 0, 2000, 4000);
        GroupPartition keepingUp = read(1, 1990, 3990, 2000, 4000);
        // Another member's: the same member being behind would make this slowness, not a stall (Rules).
        GroupPartition alsoBehind = Snapshots.offsets(1, 1000, 1500, 2000, 4000, "n");

        assertThat(ranked(List.of(orders(stalled, keepingUp)), group("g", "STABLE", 1, stalled, keepingUp)))
                .containsExactly("stuck-consumer", "consumer-lag-growing < stuck-consumer");
        assertThat(ranked(List.of(orders(stalled, alsoBehind)), group("g", "STABLE", 2, stalled, alsoBehind)))
                .containsExactly("consumer-lag-growing", "stuck-consumer");
    }

    @Test
    void anotherGroupsStallDoesNotExplainThisGroupsLag() {
        GroupPartition stalled = read(0, 0, 0, 2000, 4000);

        // Both read the same partition; b still commits, only too slowly.
        assertThat(ranked(List.of(orders(stalled)), group("a", "STABLE", 1, stalled),
                group("b", "STABLE", 1, read(0, 0, 500, 2000, 4000))))
                .containsExactly("stuck-consumer", "consumer-lag-growing < stuck-consumer", "consumer-lag-growing");
    }

    @Test
    void skewExplainsLagOnlyWhenTheLagSitsOnTheHotPartition() {
        GroupPartition[] hot = IntStream.range(0, 4)
                .mapToObj(i -> i == 0 ? read(0, 100, 300, 1000, 7000) : read(i, 1000, 1100, 1000, 1100))
                .toArray(GroupPartition[]::new);
        GroupPartition[] allBehind = hot.clone();
        allBehind[1] = read(1, 0, 0, 1000, 1100);
        allBehind[2] = read(2, 0, 0, 1000, 1100);
        allBehind[3] = read(3, 0, 0, 1000, 1100);

        assertThat(ranked(List.of(orders(hot)), group("g", "STABLE", 4, hot)))
                .containsExactly("partition-skew", "consumer-lag-growing < partition-skew");
        assertThat(ranked(List.of(orders(allBehind)), group("g", "STABLE", 4, allBehind)))
                .startsWith("consumer-lag-growing", "partition-skew");
        // A group that does not read the hot topic is not explained by it.
        TopicPart other = topic("other", partition(0, 0, 3000));
        assertThat(ranked(List.of(orders(hot), other), group("h", "STABLE", 1,
                new GroupPartition("other", 0, 0L, 10L, 0L, 3000L, "m"))))
                .containsExactly("consumer-lag-growing", "partition-skew");
    }

    @Test
    void aStallExplainsAGrowingQueueNamedAfterItsTopicOnly() {
        GroupPartition p = read(0, 0, 0, 10, 20);
        GroupPart g = group("g", "STABLE", 1, p);

        assertThat(ranked(List.of(orders(p), dlq("orders.dlq", partition(0, 0, 3))), g))
                .containsExactly("stuck-consumer", "dlq-inflow < stuck-consumer");
        assertThat(ranked(List.of(orders(p), dlq("payments.dlq", partition(0, 0, 3))), g))
                .containsExactly("stuck-consumer", "dlq-inflow");
        // A queue that is not growing holds old records, which today's stall did not put there.
        assertThat(ranked(List.of(orders(p), dlq("orders.dlq", partition(0, 3, 3))), g))
                .containsExactly("stuck-consumer", "dlq-inflow");
    }

    @Test
    void offlinePartitionsExplainUnderReplicationFromTheSameLostBroker() {
        TopicPart lost = topic("lost", new PartitionPart(0, null, List.of(3), List.of(), 0, -1, -1));
        TopicPart missing3 = topic("a", partition(0, 1, List.of(1, 2)));
        TopicPart missing2 = topic("b", partition(0, 1, List.of(1, 3)));
        TopicPart ledBy3 = topic("c", partition(0, 3, List.of(3, 1, 2)));

        assertThat(ranked(List.of(lost, missing3)))
                .containsExactly("offline-partitions", "under-replicated-partitions < offline-partitions");
        assertThat(ranked(List.of(lost, missing2)))
                .containsExactly("offline-partitions", "under-replicated-partitions");
        // Broker 3 leads a partition, so it is up and something else keeps it out of the other ISR.
        assertThat(ranked(List.of(lost, missing3, ledBy3)))
                .containsExactly("offline-partitions", "under-replicated-partitions");
    }

    /** Reports are stored as JSON: the link must come back, and a report stored before it existed has none. */
    @Test
    void theLinkSurvivesStorage() {
        GroupPartition p = read(0, 0, 0, 2000, 4000);
        List<Finding> ranked = Rules.evaluate(Snapshots.of(List.of(orders(p)), List.of(group("g", "EMPTY", 0, p))),
                Thresholds.DEFAULTS);
        JsonMapper json = JsonMapper.builder().build();
        Finding effect = ranked.get(1);
        String stored = json.writeValueAsString(effect);

        assertThat(json.readValue(stored, Finding.class)).isEqualTo(effect);
        assertThat(effect.explainedBy()).isEqualTo(
                new Finding.ExplainedBy("lag-without-members", ranked.get(0).title()));
        ObjectNode old = (ObjectNode) json.readTree(stored);
        old.remove("explainedBy");
        assertThat(json.treeToValue(old, Finding.class).explainedBy()).isNull();
    }

    @Test
    void theRankingDoesNotDependOnTheOrderOfTheSnapshot() {
        GroupPartition p = read(0, 0, 0, 2000, 4000);
        List<TopicPart> topics = new ArrayList<>(List.of(orders(p), dlq("orders.dlq", partition(0, 0, 3)),
                topic("a", partition(0, 1, List.of(1)))));
        List<GroupPart> groups = new ArrayList<>(List.of(group("g", "STABLE", 1, p), group("h", "EMPTY", 0, p)));
        List<Finding> first = Rules.evaluate(Snapshots.of(topics, groups), Thresholds.DEFAULTS);
        java.util.Collections.reverse(topics);
        java.util.Collections.reverse(groups);

        assertThat(Rules.evaluate(Snapshots.of(topics, groups), Thresholds.DEFAULTS)).isEqualTo(first);
    }
}
