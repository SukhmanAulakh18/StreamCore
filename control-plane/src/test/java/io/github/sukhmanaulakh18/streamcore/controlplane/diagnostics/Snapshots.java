package io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics;

import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.ClusterPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.GroupPartition;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.Limits;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.PartitionPart;
import io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.DiagnosticSnapshot.TopicPart;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

/** Hand-built snapshots for the rule tests: a window of 5 s, one broker unless a partition says otherwise. */
final class Snapshots {

    private Snapshots() {}

    static DiagnosticSnapshot of(List<TopicPart> topics, List<GroupPart> groups) {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        return new DiagnosticSnapshot("cluster", t, t.plusSeconds(5), 5000, new ClusterPart(3, 1), topics, groups,
                new Limits(500, 200, false, false));
    }

    static DiagnosticSnapshot topics(TopicPart... topics) {
        return of(List.of(topics), List.of());
    }

    static DiagnosticSnapshot groups(GroupPart... groups) {
        return of(List.of(), List.of(groups));
    }

    static TopicPart topic(String name, PartitionPart... partitions) {
        return new TopicPart(name, false, false, List.of(partitions));
    }

    static TopicPart dlq(String name, PartitionPart... partitions) {
        return new TopicPart(name, false, true, List.of(partitions));
    }

    /** A healthy partition with the given end offsets and start offset 0. */
    static PartitionPart partition(int id, long end1, long end2) {
        return new PartitionPart(id, 1, List.of(1, 2, 3), List.of(1, 2, 3), 0, end1, end2);
    }

    static PartitionPart partition(int id, Integer leader, List<Integer> isr) {
        return new PartitionPart(id, leader, List.of(1, 2, 3), isr, 0, leader == null ? -1 : 10, leader == null ? -1 : 10);
    }

    /** Partitions of one topic with these end offsets, unchanged between the samples. */
    static TopicPart still(String name, long... ends) {
        return topic(name, IntStream.range(0, ends.length).mapToObj(i -> partition(i, ends[i], ends[i]))
                .toArray(PartitionPart[]::new));
    }

    static GroupPart group(String id, String state, int members, GroupPartition... partitions) {
        return new GroupPart(id, state, state, members, List.of(partitions));
    }

    static GroupPartition offsets(int partition, long committed1, long committed2, long end1, long end2, String owner) {
        return new GroupPartition("orders", partition, committed1, committed2, end1, end2, owner);
    }
}
